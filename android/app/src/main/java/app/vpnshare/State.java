package app.vpnshare;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 연결 상태. VPN 서비스는 별도 프로세스(:native)에서 돌기 때문에
 * 파일 하나에 적어 두고 화면 쪽에서 읽는다. 바뀔 때마다 방송도 보낸다.
 */
class State {
	static final String ACTION = "app.vpnshare.STATE";

	String macId = "";
	String macName = "";
	String host = "";
	/** ok | wifi_lost (Wi-Fi 가 잠깐 끊겨 기다리는 중) | mac_unreachable (맥북이 답하지 않음) */
	String health = "ok";

	private static File file(Context c) {
		return new File(c.getFilesDir(), "state.json");
	}

	static void set(Context c, String macId, String macName, String host, String health) {
		try {
			JSONObject o = new JSONObject();
			o.put("mac_id", macId);
			o.put("mac_name", macName);
			o.put("host", host);
			o.put("health", health);
			try (FileOutputStream f = new FileOutputStream(file(c), false)) {
				f.write(o.toString().getBytes(StandardCharsets.UTF_8));
			}
		} catch (Exception e) {
			// 상태 표시용일 뿐이라 실패해도 연결에는 영향 없음
		}
		announce(c);
	}

	static void clear(Context c) {
		//noinspection ResultOfMethodCallIgnored
		file(c).delete();
		announce(c);
	}

	/** 연결 중이면 상태, 아니면 null. */
	static State get(Context c) {
		try {
			File f = file(c);
			if (!f.exists()) return null;
			JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
			State s = new State();
			s.macId = o.optString("mac_id");
			s.macName = o.optString("mac_name");
			s.host = o.optString("host");
			s.health = o.optString("health", "ok");
			return s;
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * 실제로 연결 중일 때만 상태를 돌려준다.
	 * 서비스가 비정상 종료돼 파일만 남은 경우(VPN 이 없는데 기록만 있음)에는 기록을 지우고 null.
	 */
	static State live(Context c) {
		State s = get(c);
		if (s == null) return null;
		ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
		if (cm != null) {
			for (Network n : cm.getAllNetworks()) {
				NetworkCapabilities caps = cm.getNetworkCapabilities(n);
				if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return s;
			}
		}
		if (System.currentTimeMillis() - file(c).lastModified() > 5000) {
			//noinspection ResultOfMethodCallIgnored
			file(c).delete();
			return null;
		}
		return s;
	}

	// ---- "연결을 원함" 표시: 사용자가 연결한 뒤 직접 끊기 전까지 남는다.
	//      뜻하지 않게 끊겼을 때(Wi-Fi 끊김, 프로세스 종료) 자동으로 다시 연결할지 판단하는 데 쓴다.

	private static File wantFile(Context c) {
		return new File(c.getFilesDir(), "want.txt");
	}

	static void setWanted(Context c, String macId) {
		try {
			if (macId == null || macId.isEmpty()) {
				//noinspection ResultOfMethodCallIgnored
				wantFile(c).delete();
			} else {
				try (FileOutputStream f = new FileOutputStream(wantFile(c), false)) {
					f.write(macId.getBytes(StandardCharsets.UTF_8));
				}
			}
		} catch (Exception e) {
			// 자동 재연결 판단용일 뿐이라 실패해도 연결에는 영향 없음
		}
	}

	/** 다시 연결하고 싶은 맥북의 ID. 없으면 빈 문자열. */
	static String wanted(Context c) {
		try {
			File f = wantFile(c);
			if (!f.exists()) return "";
			return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
		} catch (Exception e) {
			return "";
		}
	}

	private static void announce(Context c) {
		c.sendBroadcast(new Intent(ACTION).setPackage(c.getPackageName()));
	}
}
