package app.vpnshare;

import android.net.Network;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 맥북의 vpnshare 와 주고받는 요청.
 *
 * 인증 순서 (토큰 자체는 등록할 때 한 번만 오간다):
 *   1) hello   : 폰이 nonce 를 보내면 맥북이 HMAC(토큰, "mac:"+nonce) 로 답한다 -> 폰이 맥북을 확인
 *   2) connect : 맥북이 준 challenge 에 폰이 HMAC(토큰, "dev:"+challenge) 로 답한다 -> 맥북이 폰을 확인
 */
class Api {
	static class Failure extends Exception {
		final String reason;
		Failure(String reason) {
			super(reason);
			this.reason = reason;
		}
	}

	private static String read(InputStream in) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		int n;
		while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
		return new String(out.toByteArray(), StandardCharsets.UTF_8);
	}

	/** Wi-Fi 네트워크로 고정해서 요청한다. 모바일 데이터가 기본 경로여도 맥북에 닿게 하기 위해서다. */
	static JSONObject request(Network wifi, String host, int port, String path, JSONObject body, int timeoutMs)
			throws Exception {
		URL url = new URL("http", host, port, path);
		HttpURLConnection c = (HttpURLConnection) (wifi != null ? wifi.openConnection(url) : url.openConnection());
		try {
			c.setConnectTimeout(Math.min(timeoutMs, 3000));
			c.setReadTimeout(timeoutMs);
			c.setUseCaches(false);
			if (body != null) {
				byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
				c.setRequestMethod("POST");
				c.setDoOutput(true);
				c.setRequestProperty("Content-Type", "application/json");
				c.setFixedLengthStreamingMode(data.length);
				try (OutputStream o = c.getOutputStream()) {
					o.write(data);
				}
			}
			try (InputStream in = c.getInputStream()) {
				return new JSONObject(read(in));
			}
		} finally {
			c.disconnect();
		}
	}

	static JSONObject info(Network wifi, String host, int port, int timeoutMs) throws Exception {
		JSONObject o = request(wifi, host, port, "/vpnshare.json", null, timeoutMs);
		if (!"vpnshare".equals(o.optString("app"))) throw new Failure("not_vpnshare");
		return o;
	}

	static String hmacHex(String key, String msg) throws Exception {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
		StringBuilder sb = new StringBuilder();
		for (byte b : mac.doFinal(msg.getBytes(StandardCharsets.UTF_8))) sb.append(String.format("%02x", b & 0xff));
		return sb.toString();
	}

	static boolean constantEquals(String a, String b) {
		if (a == null || b == null || a.length() != b.length()) return false;
		int r = 0;
		for (int i = 0; i < a.length(); i++) r |= a.charAt(i) ^ b.charAt(i);
		return r == 0;
	}

	/** 처음 한 번 등록. 맥북 화면에서 사람이 허용을 누를 때까지 기다린다(최대 약 75초). */
	static Peer pair(Network wifi, String host, int port, String deviceId, String deviceName, String code)
			throws Exception {
		JSONObject body = new JSONObject();
		body.put("device_id", deviceId);
		body.put("device_name", deviceName);
		body.put("code", code);
		JSONObject r = request(wifi, host, port, "/vpnshare/pair", body, 80000);
		if (!r.optBoolean("ok")) throw new Failure(r.optString("reason", "failed"));
		Peer m = new Peer();
		m.id = r.optString("mac_id");
		m.name = r.optString("mac_name");
		m.token = r.optString("token");
		m.host = host;
		m.port = port;
		if (m.id.isEmpty() || m.token.isEmpty()) throw new Failure("bad_response");
		return m;
	}

	/** 1단계: 이 주소의 상대가 정말 등록해 둔 그 맥북인지 확인하고, 다음 단계에 쓸 challenge 를 받는다. */
	static String verifyMac(Network wifi, Peer m, String deviceId) throws Exception {
		String nonce = Store.randomHex(16);
		JSONObject r = request(wifi, m.host, m.port, "/vpnshare/hello?device=" + deviceId + "&nonce=" + nonce, null, 4000);
		if (!r.optBoolean("ok")) throw new Failure(r.optString("reason", "failed"));
		if (!m.id.equals(r.optString("mac_id"))) throw new Failure("other_mac");
		if (!constantEquals(hmacHex(m.token, "mac:" + nonce), r.optString("proof"))) throw new Failure("mac_auth_failed");
		return r.optString("challenge");
	}

	/** 2단계: 폰이 등록된 기기임을 맥북에 증명한다. 성공하면 맥북에 연결 알림이 뜬다. */
	static void proveDevice(Network wifi, Peer m, String deviceId, String challenge) throws Exception {
		JSONObject body = new JSONObject();
		body.put("device_id", deviceId);
		body.put("proof", hmacHex(m.token, "dev:" + challenge));
		JSONObject r = request(wifi, m.host, m.port, "/vpnshare/connect", body, 4000);
		if (!r.optBoolean("ok")) throw new Failure(r.optString("reason", "failed"));
	}

	static String explain(Exception e) {
		String r = e instanceof Failure ? ((Failure) e).reason : "";
		switch (r) {
			case "denied": return "맥북에서 거부했습니다.";
			case "timeout": return "맥북에서 시간 안에 허용을 누르지 않았습니다.";
			case "busy": return "맥북이 다른 등록 요청을 처리하는 중입니다. 잠시 뒤 다시 시도하세요.";
			case "unpaired": return "맥북에 이 폰의 등록이 없습니다. 다시 등록해 주세요.";
			case "other_mac": return "주소는 같지만 등록해 둔 맥북이 아닙니다.";
			case "mac_auth_failed": return "맥북 인증에 실패했습니다. 등록해 둔 맥북이 아닐 수 있습니다.";
			case "auth_failed": return "맥북이 이 폰의 인증을 받아들이지 않았습니다. 다시 등록해 주세요.";
			case "expired": return "인증 시간이 지났습니다. 다시 시도하세요.";
			case "not_vpnshare": return "그 주소에는 vpnshare 가 없습니다.";
			default: return "맥북에 연결할 수 없습니다. 같은 Wi-Fi 인지, 맥북에서 vpnshare 가 켜져 있는지 확인하세요.";
		}
	}
}
