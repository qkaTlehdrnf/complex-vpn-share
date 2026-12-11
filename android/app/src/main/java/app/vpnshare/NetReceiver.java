package app.vpnshare;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;

import java.util.List;

/**
 * Wi-Fi 에 연결될 때 불린다. 등록된 맥북의 공유 포트에 실제로 닿고 맥북 인증까지 확인되면
 * "연결할까요?" 알림을 띄운다. 연결 자체는 사용자가 알림을 눌러 동의한 뒤에 한다.
 */
public class NetReceiver extends BroadcastReceiver {
	static final String ACTION_WIFI = "app.vpnshare.WIFI";
	static final String CHANNEL = "ask";
	static final int NOTIFY_ID = 2;
	private static final long PROMPT_GAP_MS = 3 * 60 * 1000;

	/** Wi-Fi 연결 감시를 등록한다. 앱이 꺼져 있어도 시스템이 이 리시버를 깨운다. */
	static void register(Context c) {
		ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
		if (cm == null) return;
		int flags = PendingIntent.FLAG_UPDATE_CURRENT;
		if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
		PendingIntent pi = PendingIntent.getBroadcast(c, 10,
				new Intent(c, NetReceiver.class).setAction(ACTION_WIFI), flags);
		try {
			cm.unregisterNetworkCallback(pi);
		} catch (RuntimeException e) {
			// 등록된 적이 없는 경우
		}
		try {
			cm.registerNetworkCallback(new NetworkRequest.Builder()
					.addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), pi);
		} catch (RuntimeException e) {
			// 등록 실패 시에는 앱을 열 때만 찾는다
		}
	}

	@Override
	public void onReceive(final Context context, Intent intent) {
		String action = intent == null ? null : intent.getAction();
		if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
			register(context);
			return;
		}
		if (!ACTION_WIFI.equals(action)) return;

		final Context app = context.getApplicationContext();
		final Store store = new Store(app);
		final boolean reconnect = store.autoReconnect() && !State.wanted(app).isEmpty();
		if ((!store.autoAsk() && !reconnect) || store.macs().isEmpty() || State.live(app) != null) return;

		final PendingResult pending = goAsync();
		new Thread(new Runnable() {
			@Override
			public void run() {
				try {
					Thread.sleep(1500); // Wi-Fi 가 주소를 받을 시간을 준다
					check(app, store);
				} catch (Exception e) {
					// 못 찾으면 조용히 끝낸다
				} finally {
					pending.finish();
				}
			}
		}).start();
	}

	private static void check(Context c, Store store) throws Exception {
		Network wifi = Discovery.wifi(c);
		if (wifi == null) return;
		List<Peer> macs = store.macs();
		// 1) 마지막으로 쓰던 주소를 먼저 확인하고, 없으면 같은 대역을 훑어 찾는다
		List<Discovery.Found> found = Discovery.scan(c, wifi, macs, true);
		for (Discovery.Found f : found) {
			Peer m = store.find(f.macId);
			if (m == null) continue;
			m.host = f.host;
			m.port = f.port;
			if (!f.macName.isEmpty()) m.name = f.macName;
			// 2) 맥북 인증 확인 (등록해 둔 그 맥북이 맞는지)
			String challenge;
			try {
				challenge = Api.verifyMac(wifi, m, store.deviceId());
			} catch (Exception e) {
				continue;
			}
			store.save(m);
			// 3) 쓰던 연결이 뜻하지 않게 끊겼던 경우: 묻지 않고 다시 연결한다
			boolean wanted = store.autoReconnect() && m.id.equals(State.wanted(c));
			if (wanted) {
				try {
					Api.proveDevice(wifi, m, store.deviceId(), challenge);
					if (VpnService.prepare(c) == null) {
						TProxyService.start(c, m, store.deviceId());
						Events.add(c, "Wi-Fi 에 다시 연결됨 → 자동으로 다시 연결 시도");
						return;
					}
				} catch (Exception e) {
					Events.add(c, "자동 재연결을 시작하지 못함 → 알림으로 물어봄");
				}
			}
			if (!wanted && !store.autoAsk()) return;
			long now = System.currentTimeMillis();
			if (!wanted && now - store.lastPrompt(m.id) < PROMPT_GAP_MS) return;
			store.setLastPrompt(m.id, now);
			ask(c, m, wanted);
			return;
		}
	}

	private static void ask(Context c, Peer m, boolean again) {
		NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
		if (nm == null) return;
		nm.createNotificationChannel(new NotificationChannel(CHANNEL, "연결 제안", NotificationManager.IMPORTANCE_HIGH));
		Intent open = new Intent(c, MainActivity.class)
				.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
				.putExtra(MainActivity.EXTRA_CONNECT, m.id);
		PendingIntent pi = PendingIntent.getActivity(c, 20, open,
				PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
		Notification n = new Notification.Builder(c, CHANNEL)
				.setContentTitle(again ? "'" + m.name + "' VPN 공유가 끊겼습니다" : "'" + m.name + "' VPN 공유에 연결할까요?")
				.setContentText(again ? "눌러서 다시 연결합니다." : "같은 Wi-Fi 에서 찾았고 인증도 확인했습니다. 누르면 연결합니다.")
				.setSmallIcon(R.drawable.ic_stat)
				.setContentIntent(pi)
				.setAutoCancel(true)
				.addAction(new Notification.Action.Builder(null, "연결", pi).build())
				.build();
		try {
			nm.notify(NOTIFY_ID, n);
		} catch (SecurityException e) {
			// 알림 권한이 없으면 앱을 열 때만 묻는다
		}
	}
}
