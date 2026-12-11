/*
 * VPN 서비스. heiher/sockstun (MIT) 의 TProxyService 를 바탕으로 고쳐 썼다.
 * 폰의 모든 트래픽을 가상 네트워크(TUN)로 받아 맥북의 SOCKS5 프록시로 넘긴다.
 * 실제 변환은 네이티브 라이브러리 hev-socks5-tunnel (MIT) 이 한다.
 *
 * 끊김 대응:
 *  - Wi-Fi 가 잠깐 끊겼다 돌아오면(공유기 사이 이동 등) 터널을 그대로 두고 새 Wi-Fi 에 다시 붙인다.
 *  - Wi-Fi 가 30초 넘게 안 돌아오면 터널을 내려 모바일 데이터를 쓸 수 있게 한다.
 *    이때 "연결을 원함" 표시는 남겨서, Wi-Fi 가 돌아오면 NetReceiver 가 자동으로 다시 연결한다.
 *  - 시스템이 프로세스를 죽이면 같은 설정으로 다시 시작된다 (START_REDELIVER_INTENT).
 */

package app.vpnshare;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager.NameNotFoundException;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

public class TProxyService extends VpnService {
	private static native boolean TProxyStartService(String config_path, int fd);
	private static native boolean TProxyStopService();
	private static native boolean TProxyIsRunning();
	private static native long[] TProxyGetStats();

	public static final String ACTION_CONNECT = "app.vpnshare.CONNECT";
	public static final String ACTION_DISCONNECT = "app.vpnshare.DISCONNECT";
	static final String CHANNEL = "vpn";
	private static final long WIFI_GRACE_MS = 30000;
	private static final long HEALTH_EVERY_MS = 15000;

	static {
		System.loadLibrary("hev-socks5-tunnel");
	}

	private final Handler handler = new Handler(Looper.getMainLooper());
	private ParcelFileDescriptor tunFd = null;
	private ConnectivityManager cm = null;
	private ConnectivityManager.NetworkCallback wifiCallback = null;
	private volatile Network wifi = null;
	private volatile boolean running = false;
	private volatile String health = "ok";
	private String host = "";
	private int port = Discovery.DEFAULT_PORT;
	private String macId = "";
	private String macName = "";
	private boolean shuttingDown = false;

	private final Runnable wifiTimeout = new Runnable() {
		@Override
		public void run() {
			if (!"wifi_lost".equals(health)) return;
			Events.add(TProxyService.this, "Wi-Fi 가 30초 동안 돌아오지 않아 연결을 내림 (돌아오면 자동으로 다시 연결)");
			shutdown();
		}
	};

	/** 화면 쪽에서 부르는 시작 함수. 인증을 마친 뒤에만 부른다. */
	static void start(Context c, Peer m, String deviceId) {
		Intent i = new Intent(c, TProxyService.class).setAction(ACTION_CONNECT);
		i.putExtra("host", m.host);
		i.putExtra("port", m.port);
		i.putExtra("user", deviceId);
		i.putExtra("pass", m.token);
		i.putExtra("mac_id", m.id);
		i.putExtra("mac_name", m.name);
		c.startForegroundService(i);
	}

	static void stop(Context c) {
		c.startService(new Intent(c, TProxyService.class).setAction(ACTION_DISCONNECT));
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		String action = intent == null ? null : intent.getAction();
		if (ACTION_DISCONNECT.equals(action)) {
			State.setWanted(this, null);
			if (running) Events.add(this, "연결 끊기를 누름");
			shutdown();
			return START_NOT_STICKY;
		}
		if (!ACTION_CONNECT.equals(action)) {
			shutdown();
			return START_NOT_STICKY;
		}
		if ((flags & START_FLAG_REDELIVERY) != 0) {
			Events.add(this, "서비스가 종료됐다가 시스템에 의해 다시 시작됨 → 다시 연결");
		}
		startTunnel(intent);
		// 시스템이 프로세스를 죽이면 같은 연결 정보로 다시 시작해 달라고 한다
		return START_REDELIVER_INTENT;
	}

	@Override
	public void onRevoke() {
		Events.add(this, "다른 VPN 이 켜졌거나 VPN 권한이 취소되어 연결 종료");
		State.setWanted(this, null);
		shutdown();
		super.onRevoke();
	}

	private void startTunnel(Intent intent) {
		if (tunFd != null) return;

		host = intent.getStringExtra("host");
		port = intent.getIntExtra("port", Discovery.DEFAULT_PORT);
		String user = intent.getStringExtra("user");
		String pass = intent.getStringExtra("pass");
		macId = intent.getStringExtra("mac_id");
		macName = intent.getStringExtra("mac_name");
		if (macId == null) macId = "";
		if (macName == null) macName = "";

		// 알림부터 띄운다 (포그라운드 서비스는 시작 후 몇 초 안에 알림이 있어야 한다)
		initNotificationChannel();
		showNotification();

		if (host == null || host.isEmpty()) {
			shutdown();
			return;
		}

		cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
		wifi = Discovery.wifi(this);
		if (wifi == null || cm == null) {
			Events.add(this, "Wi-Fi 가 없어 연결하지 못함 (Wi-Fi 가 돌아오면 자동으로 다시 연결)");
			State.setWanted(this, macId);
			shutdown();
			return;
		}
		// 이 프로세스의 소켓을 Wi-Fi 로 고정한다. Wi-Fi 가 "인터넷 없음"으로 표시돼
		// 모바일 데이터가 기본 경로가 된 경우에도 맥북에 닿게 하기 위해서다.
		cm.bindProcessToNetwork(wifi);

		/* VPN */
		VpnService.Builder builder = new VpnService.Builder();
		builder.setBlocking(false);
		builder.setMtu(8500);
		builder.addAddress("198.18.0.1", 32);
		builder.addRoute("0.0.0.0", 0);
		builder.addAddress("fc00::1", 128);
		builder.addRoute("::", 0);
		// DNS 질문은 가짜 주소로 답하고, 실제 이름 풀이는 맥북(VPN) 쪽에서 한다
		builder.addDnsServer("198.18.0.2");
		try {
			// 이 앱 자신의 통신(맥북으로 가는 연결)은 VPN 을 타지 않아야 한다
			builder.addDisallowedApplication(getPackageName());
		} catch (NameNotFoundException e) {
			// 자기 자신의 패키지이므로 일어나지 않는다
		}
		builder.setUnderlyingNetworks(new Network[] { wifi });
		builder.setSession("VPN Share" + (macName.isEmpty() ? "" : " - " + macName));
		tunFd = builder.establish();
		if (tunFd == null) {
			Events.add(this, "VPN 을 만들지 못함 (VPN 권한이 없음)");
			shutdown();
			return;
		}

		/* 터널 설정 */
		File conf = new File(getCacheDir(), "tproxy.conf");
		try (FileOutputStream fos = new FileOutputStream(conf, false)) {
			String text = "misc:\n" +
				"  task-stack-size: 81920\n" +
				"tunnel:\n" +
				"  mtu: 8500\n" +
				"  icmp: 'reply'\n" +
				"socks5:\n" +
				"  port: " + port + "\n" +
				"  address: '" + host + "'\n" +
				"  udp: 'udp'\n";
			if (user != null && pass != null && !user.isEmpty() && !pass.isEmpty()) {
				text += "  username: '" + user + "'\n" +
					"  password: '" + pass + "'\n";
			}
			text += "mapdns:\n" +
				"  address: 198.18.0.2\n" +
				"  port: 53\n" +
				"  network: 240.0.0.0\n" +
				"  netmask: 240.0.0.0\n" +
				"  cache-size: 10000\n";
			fos.write(text.getBytes());
		} catch (IOException e) {
			shutdown();
			return;
		}
		TProxyStartService(conf.getAbsolutePath(), tunFd.getFd());
		running = true;
		health = "ok";
		State.setWanted(this, macId);
		State.set(this, macId, macName, host, health);
		Events.add(this, "연결됨: " + (macName.isEmpty() ? host : macName + " (" + host + ")"));

		watchWifi();
		watchHealth();
	}

	/** Wi-Fi 가 끊기고 돌아오는 것을 지켜본다. */
	private void watchWifi() {
		wifiCallback = new ConnectivityManager.NetworkCallback() {
			@Override
			public void onAvailable(Network network) {
				if (!running) return;
				boolean back = "wifi_lost".equals(health);
				if (!back && network.equals(wifi)) return;
				// 새로 붙은 Wi-Fi 로 갈아탄다. 터널은 그대로 두고 맥북으로 가는 소켓만 새 Wi-Fi 에 묶는다.
				wifi = network;
				handler.removeCallbacks(wifiTimeout);
				try {
					cm.bindProcessToNetwork(network);
					setUnderlyingNetworks(new Network[] { network });
				} catch (RuntimeException e) {
					// 묶기에 실패하면 아래 상태 점검에서 드러난다
				}
				if (back) {
					Events.add(TProxyService.this, "Wi-Fi 가 돌아옴 → 끊지 않고 이어서 사용");
					setHealth("ok");
				}
			}

			@Override
			public void onLost(Network network) {
				if (!running || !network.equals(wifi)) return;
				Events.add(TProxyService.this, "Wi-Fi 가 끊김 → 30초 동안 기다림");
				setHealth("wifi_lost");
				handler.removeCallbacks(wifiTimeout);
				handler.postDelayed(wifiTimeout, WIFI_GRACE_MS);
			}
		};
		try {
			cm.registerNetworkCallback(new NetworkRequest.Builder()
					.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
					.removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
					.build(), wifiCallback, handler);
		} catch (RuntimeException e) {
			wifiCallback = null;
		}
	}

	/** 맥북의 공유 포트가 살아 있는지 주기적으로 확인해 상태에 반영한다. 끊지는 않는다(돌아오면 그대로 이어짐). */
	private void watchHealth() {
		Thread t = new Thread(new Runnable() {
			@Override
			public void run() {
				int fails = 0;
				while (running) {
					try {
						Thread.sleep(HEALTH_EVERY_MS);
					} catch (InterruptedException e) {
						return;
					}
					if (!running || "wifi_lost".equals(health)) {
						fails = 0;
						continue;
					}
					boolean ok = reachable();
					fails = ok ? 0 : fails + 1;
					final boolean bad = fails >= 2;
					handler.post(new Runnable() {
						@Override
						public void run() {
							if (!running || "wifi_lost".equals(health)) return;
							if (bad && "ok".equals(health)) {
								Events.add(TProxyService.this, "맥북이 답하지 않음 (맥북이 잠들었거나 Wi-Fi 가 다름). 돌아오면 그대로 이어짐");
								setHealth("mac_unreachable");
							} else if (!bad && "mac_unreachable".equals(health)) {
								Events.add(TProxyService.this, "맥북이 다시 답함");
								setHealth("ok");
							}
						}
					});
				}
			}
		}, "health");
		t.setDaemon(true);
		t.start();
	}

	private boolean reachable() {
		Network n = wifi;
		if (n == null) return false;
		try (Socket s = n.getSocketFactory().createSocket()) {
			s.connect(new InetSocketAddress(host, port), 3000);
			return true;
		} catch (Exception e) {
			return false;
		}
	}

	private void setHealth(String h) {
		health = h;
		State.set(this, macId, macName, host, h);
		showNotification();
	}

	private void stopTunnel() {
		running = false;
		handler.removeCallbacks(wifiTimeout);
		State.clear(this);
		if (wifiCallback != null && cm != null) {
			try {
				cm.unregisterNetworkCallback(wifiCallback);
			} catch (RuntimeException e) {
				// 이미 해제된 경우
			}
			wifiCallback = null;
		}
		try {
			stopForeground(true);
		} catch (RuntimeException e) {
			// 포그라운드가 아니었던 경우
		}
		if (tunFd == null) return;
		TProxyStopService();
		try {
			tunFd.close();
		} catch (IOException e) {
			// 닫는 중 오류는 무시
		}
		tunFd = null;
	}

	/**
	 * 터널을 내리고 서비스를 끝낸다.
	 * 네이티브 터널은 같은 프로세스에서 다시 시작할 수 없어서 프로세스도 끝낸다 (원본 sockstun 과 같은 방식).
	 * 서비스를 먼저 멈춘 뒤에 프로세스를 끝내야 시스템이 "죽었다"고 보고 다시 살리지 않는다.
	 */
	private void shutdown() {
		if (shuttingDown) return;
		shuttingDown = true;
		stopTunnel();
		stopSelf();
		handler.postDelayed(new Runnable() {
			@Override
			public void run() {
				System.exit(0);
			}
		}, 500);
	}

	private void showNotification() {
		String title;
		String text;
		String name = macName.isEmpty() ? "맥북" : macName;
		if ("wifi_lost".equals(health)) {
			title = "Wi-Fi 다시 연결을 기다리는 중";
			text = "30초 안에 돌아오면 끊지 않고 이어집니다";
		} else if ("mac_unreachable".equals(health)) {
			title = "VPN 공유: 맥북이 답하지 않음";
			text = name + " 이(가) 잠들었거나 다른 Wi-Fi 에 있습니다. 돌아오면 이어집니다";
		} else {
			title = "VPN 공유 연결됨";
			text = name + " 을(를) 통해 인터넷 사용 중";
		}
		Intent open = new Intent(this, MainActivity.class)
				.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
		PendingIntent openPi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
		Intent off = new Intent(this, TProxyService.class).setAction(ACTION_DISCONNECT);
		PendingIntent offPi = PendingIntent.getService(this, 1, off, PendingIntent.FLAG_IMMUTABLE);
		Notification n = new Notification.Builder(this, CHANNEL)
				.setContentTitle(title)
				.setContentText(text)
				.setSmallIcon(R.drawable.ic_stat)
				.setContentIntent(openPi)
				.setOngoing(true)
				.setOnlyAlertOnce(true)
				.addAction(new Notification.Action.Builder(null, "연결 끊기", offPi).build())
				.build();
		try {
			if (Build.VERSION.SDK_INT >= 34) {
				startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
			} else {
				startForeground(1, n);
			}
		} catch (RuntimeException e) {
			// 시스템이 백그라운드에서 다시 시작한 경우 포그라운드 전환이 거부될 수 있다.
			// VPN 자체는 시스템이 붙잡고 있어 계속 동작하므로 알림 없이 진행한다.
		}
	}

	private void initNotificationChannel() {
		NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
		if (nm != null) {
			nm.createNotificationChannel(new NotificationChannel(CHANNEL, "연결 상태", NotificationManager.IMPORTANCE_LOW));
		}
	}
}
