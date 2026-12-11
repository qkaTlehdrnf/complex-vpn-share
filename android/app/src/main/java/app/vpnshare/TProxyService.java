/*
 * VPN 서비스. heiher/sockstun (MIT) 의 TProxyService 를 바탕으로 고쳐 썼다.
 * 폰의 모든 트래픽을 가상 네트워크(TUN)로 받아 맥북의 SOCKS5 프록시로 넘긴다.
 * 실제 변환은 네이티브 라이브러리 hev-socks5-tunnel (MIT) 이 한다.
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
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

public class TProxyService extends VpnService {
	private static native boolean TProxyStartService(String config_path, int fd);
	private static native boolean TProxyStopService();
	private static native boolean TProxyIsRunning();
	private static native long[] TProxyGetStats();

	public static final String ACTION_CONNECT = "app.vpnshare.CONNECT";
	public static final String ACTION_DISCONNECT = "app.vpnshare.DISCONNECT";
	static final String CHANNEL = "vpn";

	static {
		System.loadLibrary("hev-socks5-tunnel");
	}

	private ParcelFileDescriptor tunFd = null;
	private ConnectivityManager.NetworkCallback wifiCallback = null;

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
		if (intent == null || !ACTION_CONNECT.equals(intent.getAction())) {
			stopTunnel();
			stopSelf();
			return START_NOT_STICKY;
		}
		startTunnel(intent);
		return START_NOT_STICKY;
	}

	@Override
	public void onRevoke() {
		stopTunnel();
		super.onRevoke();
	}

	private void startTunnel(Intent intent) {
		if (tunFd != null) return;

		String host = intent.getStringExtra("host");
		int port = intent.getIntExtra("port", Discovery.DEFAULT_PORT);
		String user = intent.getStringExtra("user");
		String pass = intent.getStringExtra("pass");
		String macId = intent.getStringExtra("mac_id");
		String macName = intent.getStringExtra("mac_name");

		// 알림부터 띄운다 (포그라운드 서비스는 시작 후 몇 초 안에 알림이 있어야 한다)
		initNotificationChannel();
		showNotification(macName);

		if (host == null || host.isEmpty()) {
			stopTunnel();
			stopSelf();
			return;
		}

		// 이 프로세스의 소켓을 Wi-Fi 로 고정한다. Wi-Fi 가 "인터넷 없음"으로 표시돼
		// 모바일 데이터가 기본 경로가 된 경우에도 맥북에 닿게 하기 위해서다.
		final Network wifi = Discovery.wifi(this);
		ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
		if (wifi != null && cm != null) {
			cm.bindProcessToNetwork(wifi);
		}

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
		if (wifi != null) {
			builder.setUnderlyingNetworks(new Network[] { wifi });
		}
		builder.setSession("VPN Share" + (macName == null ? "" : " - " + macName));
		tunFd = builder.establish();
		if (tunFd == null) {
			stopTunnel();
			stopSelf();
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
			stopTunnel();
			stopSelf();
			return;
		}
		TProxyStartService(conf.getAbsolutePath(), tunFd.getFd());
		State.set(this, macId == null ? "" : macId, macName == null ? "" : macName, host);

		// Wi-Fi 가 끊기면 맥북에 닿을 수 없으므로 연결을 끝낸다 (그대로 두면 폰 인터넷이 막힌 것처럼 된다)
		if (cm != null && wifi != null) {
			wifiCallback = new ConnectivityManager.NetworkCallback() {
				@Override
				public void onLost(Network network) {
					if (network.equals(wifi)) stopTunnel();
				}
			};
			try {
				cm.registerNetworkCallback(new NetworkRequest.Builder()
						.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
						.removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
						.build(), wifiCallback);
			} catch (RuntimeException e) {
				wifiCallback = null;
			}
		}
	}

	private void stopTunnel() {
		State.clear(this);
		if (wifiCallback != null) {
			ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
			try {
				if (cm != null) cm.unregisterNetworkCallback(wifiCallback);
			} catch (RuntimeException e) {
				// 이미 해제된 경우
			}
			wifiCallback = null;
		}
		stopForeground(true);
		if (tunFd == null) return;

		TProxyStopService();
		try {
			tunFd.close();
		} catch (IOException e) {
			// 닫는 중 오류는 무시
		}
		tunFd = null;

		// 네이티브 터널은 같은 프로세스에서 다시 시작할 수 없어서 프로세스를 끝낸다 (원본 sockstun 과 같은 방식)
		System.exit(0);
	}

	private void showNotification(String macName) {
		Intent open = new Intent(this, MainActivity.class)
				.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
		PendingIntent openPi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
		Intent off = new Intent(this, TProxyService.class).setAction(ACTION_DISCONNECT);
		PendingIntent offPi = PendingIntent.getService(this, 1, off, PendingIntent.FLAG_IMMUTABLE);
		Notification n = new Notification.Builder(this, CHANNEL)
				.setContentTitle("VPN 공유 연결됨")
				.setContentText((macName == null || macName.isEmpty() ? "맥북" : macName) + " 을(를) 통해 인터넷 사용 중")
				.setSmallIcon(R.drawable.ic_stat)
				.setContentIntent(openPi)
				.setOngoing(true)
				.addAction(new Notification.Action.Builder(null, "연결 끊기", offPi).build())
				.build();
		if (Build.VERSION.SDK_INT >= 34) {
			startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
		} else {
			startForeground(1, n);
		}
	}

	private void initNotificationChannel() {
		NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
		if (nm != null) {
			nm.createNotificationChannel(new NotificationChannel(CHANNEL, "연결 상태", NotificationManager.IMPORTANCE_LOW));
		}
	}
}
