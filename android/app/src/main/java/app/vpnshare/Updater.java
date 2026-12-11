package app.vpnshare;

import android.net.Network;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** GitHub 릴리스에서 새 버전을 확인한다. 태그는 android-v1.2.3 형식. */
class Updater {
	static final String REPO = "qkaTlehdrnf/complex-vpn-share";
	static final String TAG_PREFIX = "android-v";

	static String apkUrl(String version) {
		return "https://github.com/" + REPO + "/releases/download/" + TAG_PREFIX + version + "/vpnshare-android.apk";
	}

	private static String fetch(Network wifi, Proxy proxy) throws Exception {
		URL url = new URL("https://api.github.com/repos/" + REPO + "/releases?per_page=30");
		HttpURLConnection c;
		if (proxy != null && wifi != null) c = (HttpURLConnection) wifi.openConnection(url, proxy);
		else if (proxy != null) c = (HttpURLConnection) url.openConnection(proxy);
		else c = (HttpURLConnection) url.openConnection();
		try {
			c.setConnectTimeout(6000);
			c.setReadTimeout(10000);
			c.setRequestProperty("Accept", "application/vnd.github+json");
			c.setRequestProperty("User-Agent", "vpnshare-android");
			try (InputStream in = c.getInputStream()) {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				byte[] buf = new byte[8192];
				int n;
				while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
				return new String(out.toByteArray(), StandardCharsets.UTF_8);
			}
		} finally {
			c.disconnect();
		}
	}

	/**
	 * 가장 높은 안드로이드 릴리스 버전. 없으면 null.
	 * GitHub 에 바로 닿지 않으면(중국 등) 알고 있는 맥북의 프록시를 거쳐 다시 시도한다.
	 */
	static String latest(Network wifi, Peer viaMac) throws Exception {
		String body;
		try {
			body = fetch(null, null);
		} catch (Exception direct) {
			if (viaMac == null || viaMac.host.isEmpty()) throw direct;
			body = fetch(wifi, new Proxy(Proxy.Type.HTTP, new InetSocketAddress(viaMac.host, viaMac.port)));
		}
		JSONArray arr = new JSONArray(body);
		String best = null;
		for (int i = 0; i < arr.length(); i++) {
			String tag = arr.getJSONObject(i).optString("tag_name");
			if (!tag.startsWith(TAG_PREFIX)) continue;
			String v = tag.substring(TAG_PREFIX.length());
			if (best == null || compare(v, best) > 0) best = v;
		}
		return best;
	}

	/** 버전 비교. a 가 더 높으면 양수. */
	static int compare(String a, String b) {
		String[] x = a.split("\\."), y = b.split("\\.");
		for (int i = 0; i < Math.max(x.length, y.length); i++) {
			int p = i < x.length ? num(x[i]) : 0;
			int q = i < y.length ? num(y[i]) : 0;
			if (p != q) return p - q;
		}
		return 0;
	}

	private static int num(String s) {
		try {
			return Integer.parseInt(s.replaceAll("\\D", ""));
		} catch (NumberFormatException e) {
			return 0;
		}
	}
}
