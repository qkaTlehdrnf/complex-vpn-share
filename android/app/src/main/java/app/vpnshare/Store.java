package app.vpnshare;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/** 앱 설정과 등록된 맥북 목록. 업데이트해도 그대로 남는다. */
class Store {
	private final SharedPreferences p;

	Store(Context c) {
		p = c.getApplicationContext().getSharedPreferences("vpnshare", Context.MODE_PRIVATE);
	}

	static String randomHex(int bytes) {
		byte[] b = new byte[bytes];
		new SecureRandom().nextBytes(b);
		StringBuilder sb = new StringBuilder();
		for (byte x : b) sb.append(String.format("%02x", x & 0xff));
		return sb.toString();
	}

	synchronized String deviceId() {
		String id = p.getString("device_id", "");
		if (id.isEmpty()) {
			id = "dev_" + randomHex(8);
			p.edit().putString("device_id", id).apply();
		}
		return id;
	}

	String deviceName() {
		String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
		String model = Build.MODEL == null ? "Android" : Build.MODEL;
		if (maker.isEmpty() || model.toLowerCase().startsWith(maker.toLowerCase())) return model;
		return maker + " " + model;
	}

	boolean autoAsk() { return p.getBoolean("auto_ask", true); }
	void setAutoAsk(boolean v) { p.edit().putBoolean("auto_ask", v).apply(); }

	boolean autoReconnect() { return p.getBoolean("auto_reconnect", true); }
	void setAutoReconnect(boolean v) { p.edit().putBoolean("auto_reconnect", v).apply(); }

	String lastVersion() { return p.getString("last_version", ""); }
	void setLastVersion(String v) { p.edit().putString("last_version", v).apply(); }

	long lastUpdateCheck() { return p.getLong("last_update_check", 0); }
	void setLastUpdateCheck(long t) { p.edit().putLong("last_update_check", t).apply(); }

	long lastPrompt(String macId) { return p.getLong("prompt_" + macId, 0); }
	void setLastPrompt(String macId, long t) { p.edit().putLong("prompt_" + macId, t).apply(); }

	synchronized List<Peer> macs() {
		List<Peer> out = new ArrayList<>();
		try {
			JSONArray a = new JSONArray(p.getString("macs", "[]"));
			for (int i = 0; i < a.length(); i++) out.add(Peer.fromJson(a.getJSONObject(i)));
		} catch (JSONException e) {
			// 손상된 경우 빈 목록으로 시작
		}
		return out;
	}

	synchronized Peer find(String id) {
		for (Peer m : macs()) if (m.id.equals(id)) return m;
		return null;
	}

	private void write(List<Peer> list) {
		JSONArray a = new JSONArray();
		try {
			for (Peer m : list) a.put(m.toJson());
		} catch (JSONException e) {
			return;
		}
		p.edit().putString("macs", a.toString()).apply();
	}

	synchronized void save(Peer mac) {
		List<Peer> list = macs();
		boolean found = false;
		for (int i = 0; i < list.size(); i++) {
			if (list.get(i).id.equals(mac.id)) {
				list.set(i, mac);
				found = true;
			}
		}
		if (!found) list.add(mac);
		write(list);
	}

	synchronized void remove(String id) {
		List<Peer> list = macs();
		List<Peer> keep = new ArrayList<>();
		for (Peer m : list) if (!m.id.equals(id)) keep.add(m);
		write(keep);
	}
}
