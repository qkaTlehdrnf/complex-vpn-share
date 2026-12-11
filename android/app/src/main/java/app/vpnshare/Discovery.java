package app.vpnshare;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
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

	private static List<LinkAddress> ipv4(Context c, Network wifi) {
		List<LinkAddress> out = new ArrayList<>();
		ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
		LinkProperties lp = cm == null ? null : cm.getLinkProperties(wifi);
		if (lp == null) return out;
		for (LinkAddress la : lp.getLinkAddresses()) {
			if (la.getAddress() instanceof Inet4Address) out.add(la);
		}
		return out;
	}

	/** 진단용: 이 폰의 Wi-Fi 주소와 대역. 예: 172.20.3.7/22 */
	static String describe(Context c, Network wifi) {
		StringBuilder sb = new StringBuilder();
		for (LinkAddress la : ipv4(c, wifi)) {
			if (sb.length() > 0) sb.append(", ");
			sb.append(la.getAddress().getHostAddress()).append("/").append(la.getPrefixLength());
		}
		return sb.length() == 0 ? "알 수 없음" : sb.toString();
	}

	private static int toInt(byte[] a) {
		return ((a[0] & 0xff) << 24) | ((a[1] & 0xff) << 16) | ((a[2] & 0xff) << 8) | (a[3] & 0xff);
	}

	private static String toText(int v) {
		return ((v >>> 24) & 0xff) + "." + ((v >>> 16) & 0xff) + "." + ((v >>> 8) & 0xff) + "." + (v & 0xff);
	}

	/**
	 * 이 Wi-Fi 대역에서 하나씩 확인해 볼 후보 주소. 내 주소는 뺀다.
	 * 대역이 넓은 Wi-Fi(학교, 회사)도 있어서 내 주소 주변 최대 1022개(/22)까지 보고,
	 * 내 주소와 가까운 것부터 확인하도록 /24 를 앞에 둔다.
	 */
	static List<String> candidates(Context c, Network wifi) {
		Set<String> out = new LinkedHashSet<>();
		for (LinkAddress la : ipv4(c, wifi)) {
			int me = toInt(la.getAddress().getAddress());
			int prefix = Math.max(22, Math.min(30, la.getPrefixLength()));
			int near = me & 0xffffff00;
			for (int i = 1; i <= 254; i++) if ((near | i) != me) out.add(toText(near | i));
			if (prefix < 24) {
				int mask = -1 << (32 - prefix);
				int base = me & mask;
				int size = 1 << (32 - prefix);
				for (int i = 1; i < size - 1; i++) if ((base | i) != me) out.add(toText(base | i));
			}
		}
		return new ArrayList<>(out);
	}

	/**
	 * UDP 방송으로 찾기. 같은 Wi-Fi 의 모든 기기에 한 번에 물어보므로 대역이 넓어도 빠르다.
	 * 답한 주소는 그 뒤에 probe 로 포트 접속까지 다시 확인한다.
	 */
	static List<String[]> broadcast(Context c, Network wifi, Set<Integer> ports) {
		List<String[]> hosts = new ArrayList<>();
		try (DatagramSocket s = new DatagramSocket()) {
			wifi.bindSocket(s);
			s.setBroadcast(true);
			s.setSoTimeout(300);
			byte[] ask = "vpnshare-discover".getBytes(StandardCharsets.UTF_8);
			Set<String> targets = new LinkedHashSet<>();
			targets.add("255.255.255.255");
			for (LinkAddress la : ipv4(c, wifi)) {
				int me = toInt(la.getAddress().getAddress());
				int p = la.getPrefixLength();
				if (p > 0 && p < 31) targets.add(toText(me | ~(-1 << (32 - p))));
			}
			Set<String> seen = new LinkedHashSet<>();
			long end = System.currentTimeMillis() + 1800;
			int round = 0;
			while (System.currentTimeMillis() < end) {
				if (round++ < 3) {
					for (String t : targets) {
						for (int port : ports) {
							try {
								s.send(new DatagramPacket(ask, ask.length, InetAddress.getByName(t), port));
							} catch (Exception e) {
								// 이 대상으로는 못 보내는 경우가 있다 (다음 대상으로)
							}
						}
					}
				}
				try {
					byte[] buf = new byte[2048];
					DatagramPacket in = new DatagramPacket(buf, buf.length);
					s.receive(in);
					JSONObject o = new JSONObject(new String(buf, 0, in.getLength(), StandardCharsets.UTF_8));
					String host = in.getAddress().getHostAddress();
					if ("vpnshare".equals(o.optString("app")) && seen.add(host)) {
						hosts.add(new String[] { host, String.valueOf(o.optInt("port", DEFAULT_PORT)) });
					}
				} catch (SocketTimeoutException e) {
					// 아직 답이 없으면 다시 보낸다
				}
			}
		} catch (Exception e) {
			// 방송이 막힌 Wi-Fi 에서는 아래의 주소 훑기로 넘어간다
		}
		return hosts;
	}

	/**
	 * 찾기. 알고 있는 주소(등록된 맥북의 마지막 주소) → UDP 방송 → 같은 대역 주소 훑기 순서.
	 * 보통 2~3초, 방송이 막힌 넓은 대역에서는 10초쯤 걸린다.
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
		// 1) 방송으로 한 번에 물어본다
		for (String[] hp : broadcast(c, wifi, ports)) {
			Found f = probe(wifi, hp[0], Integer.parseInt(hp[1]), 1500);
			if (f != null && seen.add(f.macId)) found.add(f);
		}
		if (!found.isEmpty()) return new ArrayList<>(found);
		// 2) 방송에 답이 없으면 주소를 하나씩 확인한다
		// 한꺼번에 많은 주소를 두드리면 폰이 상대를 찾는(ARP) 데 시간이 걸려서, 접속 제한 시간을 넉넉히 준다
		List<String> hosts = candidates(c, wifi);
		ExecutorService pool = Executors.newFixedThreadPool(hosts.size() > 300 ? 128 : 64);
		for (final String host : hosts) {
			for (final int port : ports) {
				pool.execute(new Runnable() {
					@Override
					public void run() {
						Found f = probe(wifi, host, port, 1000);
						if (f != null && seen.add(f.macId)) found.add(f);
					}
				});
			}
		}
		pool.shutdown();
		try {
			pool.awaitTermination(15, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		pool.shutdownNow();
		return new ArrayList<>(found);
	}
}
