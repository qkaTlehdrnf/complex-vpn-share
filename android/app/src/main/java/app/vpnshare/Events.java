package app.vpnshare;

import android.content.Context;
import android.content.Intent;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 연결이 왜 끊겼는지 볼 수 있게 남기는 짧은 기록. 화면의 "최근 기록"에 나온다.
 * VPN 서비스(별도 프로세스)와 화면 쪽이 같은 파일에 덧붙인다.
 */
class Events {
	private static final int MAX_BYTES = 12000;

	private static File file(Context c) {
		return new File(c.getFilesDir(), "events.log");
	}

	static synchronized void add(Context c, String text) {
		try {
			File f = file(c);
			if (f.length() > MAX_BYTES) {
				// 오래된 앞부분을 잘라 낸다
				String all = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
				String keep = all.substring(all.length() / 2);
				int nl = keep.indexOf('\n');
				try (FileOutputStream o = new FileOutputStream(f, false)) {
					o.write((nl >= 0 ? keep.substring(nl + 1) : keep).getBytes(StandardCharsets.UTF_8));
				}
			}
			String line = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date()) + "  " + text + "\n";
			try (FileOutputStream o = new FileOutputStream(f, true)) {
				o.write(line.getBytes(StandardCharsets.UTF_8));
			}
		} catch (Exception e) {
			// 기록은 진단용이라 실패해도 동작에는 영향 없음
		}
		c.sendBroadcast(new Intent(State.ACTION).setPackage(c.getPackageName()));
	}

	/** 최근 n줄. 새 것이 위로 오게 뒤집어서 돌려준다. */
	static String tail(Context c, int n) {
		try {
			File f = file(c);
			if (!f.exists()) return "";
			String[] lines = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n");
			StringBuilder sb = new StringBuilder();
			for (int i = lines.length - 1, k = 0; i >= 0 && k < n; i--) {
				if (lines[i].isEmpty()) continue;
				if (sb.length() > 0) sb.append('\n');
				sb.append(lines[i]);
				k++;
			}
			return sb.toString();
		} catch (Exception e) {
			return "";
		}
	}
}
