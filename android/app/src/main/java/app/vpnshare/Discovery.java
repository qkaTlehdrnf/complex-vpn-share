package app.vpnshare;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 같은 Wi-Fi 에서 vpnshare 가 켜진 맥북을 찾는다.
 * Wi-Fi 이름은 보지 않는다. 공유 포트에 실제로 접속이 되고, vpnshare 라고 답하는 주소만 찾은 것으로 친다.
 */
class Discovery {
	static final int DEFAULT_PORT = 7899;

	static class Found {
		String host;
		int port;
		String macId;
		String macName;
		String version;
		boolean lock;
	}

	/** 지금 연결된 Wi-Fi 네트워크 (VPN 제외). 없으면 null. */
	static Network wifi(Context c) {
		ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
		if (cm == null) return null;
		for (Network n : cm.getAllNetworks()) {
			NetworkCapabilities caps = cm.getNetworkCapabilities(n);
			if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
					&& !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
				return n;
			}
		}
		return null;
	}

	/** 한 주소를 확인한다. 포트가 열려 있고 vpnshare 가 답하면 Found, 아니면 null. */
	static Found probe(Network wifi, String host, int port, int connectMs) {
		try (Socket s = wifi.getSocketFactory().createSocket()) {
			s.connect(new InetSocketAddress(host, port), connectMs);
		} catch (Exception e) {
			return null;
		}
		try {
			JSONObject o = Api.info(wifi, host, port, 2500);
			Found f = new Found();
			f.host = host;
			f.port = port;
			f.macId = o.optString("mac_id");
			f.macName = o.optString("mac_name");
			f.version = o.optString("version");
			f.lock = o.optBoolean("lock");
			return f.macId.isEmpty() ? null : f;
		} catch (Exception e) {
			return null;
		}
	}

	/** 이 Wi-Fi 의 같은 대역(최대 254개 주소)에서 찾을 후보 주소. 내 주소는 뺀다. */
	static List<String> candidates(Context c, Network wifi) {
		List<String> out = new ArrayList<>();
		ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
		LinkProperties lp = cm == null ? null : cm.getLinkProperties(wifi);
		if (lp == null) return out;
		for (LinkAddress la : lp.getLinkAddresses()) {
			if (!(la.getAddress() instanceof Inet4Address)) continue;
			byte[] a = la.getAddress().getAddress();
			int me = a[3] & 0xff;
			String base = (a[0] & 0xff) + "." + (a[1] & 0xff) + "." + (a[2] & 0xff) + ".";
			for (int i = 1; i <= 254; i++) if (i != me) out.add(base + i);
		}
		return out;
	}

	/**
	 * 찾기. 먼저 알고 있는 주소(등록된 맥북의 마지막 주소)를 보고, 그다음 같은 대역 전체를 훑는다.
	 * 보통 2~4초 걸린다.
	 */
	static List<Found> scan(Context c, Network wifi, List<Peer> known) {
		return scan(c, wifi, known, false);
	}

	/** knownOnlyIfFound 가 true 면, 알고 있는 주소에서 하나라도 찾았을 때 대역 훑기를 건너뛴다 (백그라운드용). */
	static List<Found> scan(Context c, Network wifi, List<Peer> known, boolean knownOnlyIfFound) {
		final List<Found> found = Collections.synchronizedList(new ArrayList<Found>());
		if (wifi == null) return found;
		final Set<String> seen = Collections.synchronizedSet(new LinkedHashSet<String>());
		Set<Integer> ports = new LinkedHashSet<>();
		ports.add(DEFAULT_PORT);
		for (Peer m : known) {
			ports.add(m.port);
			if (m.host.isEmpty()) continue;
			Found f = probe(wifi, m.host, m.port, 600);
			if (f != null && seen.add(f.macId)) found.add(f);
		}
		if (knownOnlyIfFound && !found.isEmpty()) return new ArrayList<>(found);
		ExecutorService pool = Executors.newFixedThreadPool(48);
		for (final String host : candidates(c, wifi)) {
			for (final int port : ports) {
				pool.execute(new Runnable() {
					@Override
					public void run() {
						Found f = probe(wifi, host, port, 400);
						if (f != null && seen.add(f.macId)) found.add(f);
					}
				});
			}
		}
		pool.shutdown();
		try {
			pool.awaitTermination(8, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		pool.shutdownNow();
		return new ArrayList<>(found);
	}
}
