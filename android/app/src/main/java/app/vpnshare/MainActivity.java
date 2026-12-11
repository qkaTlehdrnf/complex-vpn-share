package app.vpnshare;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 화면 하나짜리 앱.
 * 열면 같은 Wi-Fi 에서 맥북을 찾고, 등록된 맥북이 인증까지 확인되면 "연결할까요?"를 묻는다.
 */
public class MainActivity extends Activity {
	static final String EXTRA_CONNECT = "connect_mac";
	private static final int REQ_VPN = 1;
	private static final int REQ_NOTIFY = 2;

	private Store store;
	private final Handler ui = new Handler(Looper.getMainLooper());

	private TextView statusTitle, statusSub, message, versionText, logText;
	private Button mainButton;
	private LinearLayout listBox;

	private List<Discovery.Found> found = new ArrayList<>();
	private final Set<String> verified = new HashSet<>();
	private final Set<String> asked = new HashSet<>();
	private boolean scanning = false;
	private boolean busy = false;
	private Peer pendingVpn = null;
	private AlertDialog dialog = null;
	private boolean night = false;

	private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
		@Override
		public void onReceive(Context context, Intent intent) {
			refresh();
		}
	};

	// ------------------------------------------------------------------ 화면 구성

	private int dp(int v) {
		return Math.round(v * getResources().getDisplayMetrics().density);
	}

	private LinearLayout card() {
		LinearLayout box = new LinearLayout(this);
		box.setOrientation(LinearLayout.VERTICAL);
		GradientDrawable bg = new GradientDrawable();
		bg.setColor(night ? 0xFF262B33 : 0xFFF0F3F7);
		bg.setCornerRadius(dp(16));
		box.setBackground(bg);
		box.setPadding(dp(18), dp(16), dp(18), dp(16));
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		lp.setMargins(0, 0, 0, dp(14));
		box.setLayoutParams(lp);
		return box;
	}

	private TextView text(String s, int sp, boolean bold) {
		TextView t = new TextView(this);
		t.setText(s);
		t.setTextSize(sp);
		if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
		return t;
	}

	private TextView dim(String s, int sp) {
		TextView t = text(s, sp, false);
		t.setAlpha(0.7f);
		return t;
	}

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		store = new Store(this);
		night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
				== Configuration.UI_MODE_NIGHT_YES;

		ScrollView scroll = new ScrollView(this);
		scroll.setFitsSystemWindows(true);
		LinearLayout root = new LinearLayout(this);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setPadding(dp(18), dp(22), dp(18), dp(28));
		scroll.addView(root);

		TextView title = text("VPN Share", 26, true);
		title.setPadding(dp(4), 0, 0, dp(2));
		root.addView(title);
		TextView subtitle = dim("맥북의 VPN 을 이 폰에서 함께 쓰기", 14);
		subtitle.setPadding(dp(4), 0, 0, dp(16));
		root.addView(subtitle);

		// 상태 카드: 가장 자주 누르는 버튼을 화면 맨 위에 고정
		LinearLayout status = card();
		statusTitle = text("연결 안 됨", 22, true);
		statusSub = dim("", 14);
		statusSub.setPadding(0, dp(4), 0, dp(12));
		mainButton = new Button(this);
		status.addView(statusTitle);
		status.addView(statusSub);
		status.addView(mainButton);
		message = text("", 14, false);
		message.setPadding(0, dp(10), 0, 0);
		status.addView(message);
		root.addView(status);

		// 찾은 맥북 목록
		LinearLayout list = card();
		list.addView(text("맥북", 16, true));
		listBox = new LinearLayout(this);
		listBox.setOrientation(LinearLayout.VERTICAL);
		list.addView(listBox);
		Button manual = new Button(this);
		manual.setText("주소 직접 입력");
		manual.setOnClickListener(new View.OnClickListener() {
			@Override
			public void onClick(View v) {
				manualEntry();
			}
		});
		list.addView(manual);
		root.addView(list);

		// 설정
		LinearLayout settings = card();
		settings.addView(text("설정", 16, true));
		Switch auto = new Switch(this);
		auto.setText("등록된 맥북을 같은 Wi-Fi 에서 찾으면 연결할지 물어보기");
		auto.setTextSize(14);
		auto.setChecked(store.autoAsk());
		auto.setPadding(0, dp(10), 0, dp(10));
		auto.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
			@Override
			public void onCheckedChanged(CompoundButton b, boolean on) {
				store.setAutoAsk(on);
			}
		});
		settings.addView(auto);
		Switch again = new Switch(this);
		again.setText("연결이 끊기면 자동으로 다시 연결 (직접 [연결 끊기]를 누르기 전까지)");
		again.setTextSize(14);
		again.setChecked(store.autoReconnect());
		again.setPadding(0, dp(10), 0, dp(10));
		again.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
			@Override
			public void onCheckedChanged(CompoundButton b, boolean on) {
				store.setAutoReconnect(on);
			}
		});
		settings.addView(again);
		versionText = dim("버전 v" + currentVersion(), 14);
		settings.addView(versionText);
		Button update = new Button(this);
		update.setText("지금 업데이트 확인");
		update.setOnClickListener(new View.OnClickListener() {
			@Override
			public void onClick(View v) {
				checkUpdate(true);
			}
		});
		settings.addView(update);
		root.addView(settings);

		// 최근 기록: 언제 왜 끊겼는지 보는 곳
		LinearLayout logCard = card();
		logCard.addView(text("최근 기록", 16, true));
		logText = dim("", 12);
		logText.setPadding(0, dp(8), 0, 0);
		logText.setTextIsSelectable(true);
		logCard.addView(logText);
		root.addView(logCard);

		setContentView(scroll);

		NetReceiver.register(this);
		if (Build.VERSION.SDK_INT >= 33
				&& checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
			requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIFY);
		}

		// 업데이트가 적용된 뒤 첫 실행이면 완료 안내
		String now = currentVersion();
		String before = store.lastVersion();
		if (!before.isEmpty() && !before.equals(now)) {
			show(new AlertDialog.Builder(this)
					.setTitle("업데이트 완료")
					.setMessage("v" + before + " → v" + now + "\n등록한 맥북과 설정은 그대로입니다.")
					.setPositiveButton("확인", null));
		}
		store.setLastVersion(now);

		if (System.currentTimeMillis() - store.lastUpdateCheck() > 24L * 60 * 60 * 1000) {
			checkUpdate(false);
		}
		handleIntent(getIntent());
	}

	@Override
	protected void onNewIntent(Intent intent) {
		super.onNewIntent(intent);
		setIntent(intent);
		handleIntent(intent);
	}

	/** "연결할까요?" 알림을 눌러 들어온 경우: 누른 것이 동의이므로 바로 연결한다. */
	private void handleIntent(Intent intent) {
		if (intent == null) return;
		String id = intent.getStringExtra(EXTRA_CONNECT);
		if (id == null) return;
		intent.removeExtra(EXTRA_CONNECT);
		Peer m = store.find(id);
		if (m != null && State.live(this) == null) {
			asked.add(id);
			connect(m);
		}
	}

	@Override
	protected void onResume() {
		super.onResume();
		IntentFilter f = new IntentFilter(State.ACTION);
		if (Build.VERSION.SDK_INT >= 33) {
			registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
		} else {
			registerReceiver(stateReceiver, f);
		}
		refresh();
		if (State.live(this) == null && !busy) scan();
	}

	@Override
	protected void onPause() {
		super.onPause();
		unregisterReceiver(stateReceiver);
	}

	@Override
	protected void onDestroy() {
		if (dialog != null) dialog.dismiss();
		super.onDestroy();
	}

	private void show(AlertDialog.Builder b) {
		if (isFinishing()) return;
		if (dialog != null) dialog.dismiss();
		dialog = b.show();
	}

	private void say(String s) {
		message.setText(s);
		message.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
	}

	private String currentVersion() {
		try {
			return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
		} catch (PackageManager.NameNotFoundException e) {
			return "?";
		}
	}

	private boolean vpnActive() {
		ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
		if (cm == null) return false;
		for (Network n : cm.getAllNetworks()) {
			NetworkCapabilities caps = cm.getNetworkCapabilities(n);
			if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
		}
		return false;
	}

	// ------------------------------------------------------------------ 상태 표시

	private void refresh() {
		final State s = State.live(this);
		String log = Events.tail(this, 25);
		logText.setText(log.isEmpty() ? "아직 기록이 없습니다." : log);
		if (s != null) {
			if ("wifi_lost".equals(s.health)) {
				statusTitle.setText("Wi-Fi 를 기다리는 중");
				statusTitle.setTextColor(0xFFD98A1F);
				statusSub.setText("Wi-Fi 가 끊겼습니다. 30초 안에 돌아오면 끊지 않고 이어집니다.");
			} else if ("mac_unreachable".equals(s.health)) {
				statusTitle.setText("맥북이 답하지 않음");
				statusTitle.setTextColor(0xFFD98A1F);
				statusSub.setText("'" + s.macName + "' 맥북이 잠들었거나 다른 Wi-Fi 에 있습니다. 돌아오면 그대로 이어집니다.");
			} else {
				statusTitle.setText("연결됨");
				statusTitle.setTextColor(0xFF2E9E6B);
				statusSub.setText("'" + s.macName + "' 맥북을 통해 인터넷을 쓰는 중");
			}
			mainButton.setText("연결 끊기");
			mainButton.setOnClickListener(new View.OnClickListener() {
				@Override
				public void onClick(View v) {
					State.setWanted(MainActivity.this, null);
					TProxyService.stop(MainActivity.this);
					say("연결을 끊었습니다.");
					ui.postDelayed(new Runnable() {
						@Override
						public void run() {
							refresh();
						}
					}, 800);
				}
			});
		} else {
			statusTitle.setText("연결 안 됨");
			statusTitle.setTextColor(night ? 0xFFE6E6E6 : 0xFF222222);
			statusSub.setText(Discovery.wifi(this) == null
					? "Wi-Fi 에 연결되어 있지 않습니다. 맥북과 같은 Wi-Fi 에 연결하세요."
					: "맥북과 같은 Wi-Fi 에 있으면 자동으로 찾습니다.");
			mainButton.setText("맥북 다시 찾기");
			mainButton.setOnClickListener(new View.OnClickListener() {
				@Override
				public void onClick(View v) {
					scan();
				}
			});
		}
		renderList();
	}

	// ------------------------------------------------------------------ 찾기

	private void scan() {
		if (scanning) return;
		final Network wifi = Discovery.wifi(this);
		if (wifi == null) {
			say("Wi-Fi 에 연결되어 있지 않습니다.");
			return;
		}
		scanning = true;
		say("같은 Wi-Fi 에서 맥북을 찾는 중…");
		new Thread(new Runnable() {
			@Override
			public void run() {
				final List<Discovery.Found> list = Discovery.scan(MainActivity.this, wifi, store.macs());
				final Set<String> ok = new HashSet<>();
				for (Discovery.Found f : list) {
					Peer m = store.find(f.macId);
					if (m == null) continue;
					m.host = f.host;
					m.port = f.port;
					if (!f.macName.isEmpty()) m.name = f.macName;
					store.save(m);
					try {
						Api.verifyMac(wifi, m, store.deviceId());
						ok.add(m.id);
					} catch (Exception e) {
						// 인증 실패한 맥북은 목록에 "다시 등록 필요"로 표시된다
					}
				}
				ui.post(new Runnable() {
					@Override
					public void run() {
						scanning = false;
						found = list;
						verified.clear();
						verified.addAll(ok);
						if (list.isEmpty()) {
							say("맥북을 찾지 못했습니다. (이 폰의 Wi-Fi 주소: " + Discovery.describe(MainActivity.this, wifi) + ")\n· 맥북과 같은 Wi-Fi 인지 확인\n· 맥북의 vpnshare 가 v1.4.1 이상인지 확인 (맥북에서 vpnshare update)\n· 그래도 안 되면 아래 [주소 직접 입력]에 맥북 주소를 넣어 보세요");
						} else {
							say("맥북 " + list.size() + "대를 찾았습니다.");
						}
						renderList();
						maybeAsk();
					}
				});
			}
		}).start();
	}

	/** 등록돼 있고 인증까지 확인된 맥북이 있으면 연결할지 묻는다. 같은 맥북은 앱을 켠 동안 한 번만 묻는다. */
	private void maybeAsk() {
		if (busy || State.live(this) != null) return;
		// 쓰던 연결이 뜻하지 않게 끊겼던 경우: 묻지 않고 다시 연결한다
		String want = store.autoReconnect() ? State.wanted(this) : "";
		if (!want.isEmpty() && verified.contains(want)) {
			Peer m = store.find(want);
			if (m != null) {
				asked.add(want);
				say("끊겼던 연결을 다시 잇는 중…");
				connect(m);
				return;
			}
		}
		if (!store.autoAsk()) return;
		for (Discovery.Found f : found) {
			if (!verified.contains(f.macId) || asked.contains(f.macId)) continue;
			final Peer m = store.find(f.macId);
			if (m == null) continue;
			asked.add(f.macId);
			show(new AlertDialog.Builder(this)
					.setTitle("연결할까요?")
					.setMessage("'" + m.name + "' 맥북의 VPN 공유를 찾았습니다.\n\n"
							+ "· 공유 포트 접속 확인\n· 맥북 인증 확인 (등록해 둔 맥북이 맞음)")
					.setPositiveButton("연결", new DialogInterface.OnClickListener() {
						@Override
						public void onClick(DialogInterface d, int w) {
							connect(m);
						}
					})
					.setNegativeButton("나중에", null));
			return;
		}
	}

	private void renderList() {
		listBox.removeAllViews();
		boolean connected = State.live(this) != null;
		Set<String> shown = new HashSet<>();
		for (final Discovery.Found f : found) {
			shown.add(f.macId);
			final Peer m = store.find(f.macId);
			String sub;
			String action;
			if (m == null) {
				sub = f.host + " · 등록 안 됨";
				action = "등록";
			} else if (verified.contains(f.macId)) {
				sub = f.host + " · 등록됨 · 인증 확인";
				action = "연결";
			} else {
				sub = f.host + " · 인증 실패 (다시 등록 필요)";
				action = "다시 등록";
			}
			final boolean canConnect = m != null && verified.contains(f.macId);
			addRow(f.macName, sub, connected ? null : action, new View.OnClickListener() {
				@Override
				public void onClick(View v) {
					if (canConnect) connect(m);
					else pair(f);
				}
			}, m);
		}
		for (Peer m : store.macs()) {
			if (shown.contains(m.id)) continue;
			addRow(m.name, "등록됨 · 지금 이 Wi-Fi 에서는 찾지 못함", null, null, m);
		}
		if (listBox.getChildCount() == 0) {
			TextView none = dim("아직 찾은 맥북이 없습니다.\n맥북에 vpnshare 를 설치하고 같은 Wi-Fi 에 연결하면 여기에 나타납니다.", 14);
			none.setPadding(0, dp(8), 0, dp(8));
			listBox.addView(none);
		}
	}

	private void addRow(String name, String sub, String action, View.OnClickListener onAction, final Peer paired) {
		LinearLayout row = new LinearLayout(this);
		row.setOrientation(LinearLayout.HORIZONTAL);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.setPadding(0, dp(10), 0, dp(10));
		LinearLayout texts = new LinearLayout(this);
		texts.setOrientation(LinearLayout.VERTICAL);
		texts.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		texts.addView(text(name == null || name.isEmpty() ? "맥북" : name, 16, true));
		texts.addView(dim(sub, 13));
		row.addView(texts);
		if (action != null) {
			Button b = new Button(this);
			b.setText(action);
			b.setOnClickListener(onAction);
			row.addView(b);
		}
		if (paired != null) {
			// 길게 누르면 등록 해제
			row.setOnLongClickListener(new View.OnLongClickListener() {
				@Override
				public boolean onLongClick(View v) {
					confirmUnpair(paired);
					return true;
				}
			});
			texts.addView(dim("길게 눌러 등록 해제", 11));
		}
		listBox.addView(row);
	}

	private void confirmUnpair(final Peer m) {
		show(new AlertDialog.Builder(this)
				.setTitle("등록 해제")
				.setMessage("'" + m.name + "' 맥북의 등록을 이 폰에서 지울까요?\n"
						+ "맥북 쪽 기록은 맥북 터미널에서  vpnshare unpair  로 지울 수 있습니다.")
				.setPositiveButton("해제", new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface d, int w) {
						store.remove(m.id);
						verified.remove(m.id);
						if (m.id.equals(State.wanted(MainActivity.this))) State.setWanted(MainActivity.this, null);
						renderList();
						Toast.makeText(MainActivity.this, "등록을 해제했습니다.", Toast.LENGTH_SHORT).show();
					}
				})
				.setNegativeButton("취소", null));
	}

	private void manualEntry() {
		final EditText input = new EditText(this);
		input.setHint("예: 172.20.1.49 또는 172.20.1.49:7899");
		input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
		input.setSingleLine(true);
		LinearLayout wrap = new LinearLayout(this);
		wrap.setPadding(dp(20), dp(8), dp(20), 0);
		wrap.addView(input, new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		show(new AlertDialog.Builder(this)
				.setTitle("맥북 주소 입력")
				.setMessage("맥북 터미널에서  vpnshare  를 실행하면 주소가 나옵니다.")
				.setView(wrap)
				.setPositiveButton("확인", new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface d, int w) {
						// 편하게 친 입력을 받아 준다: 앞뒤 공백, http://, 끝의 / 제거
						String s = input.getText().toString().trim()
								.replaceFirst("^https?://", "").replaceAll("/+$", "");
						String host = s;
						int port = Discovery.DEFAULT_PORT;
						int colon = s.lastIndexOf(':');
						if (colon > 0) {
							host = s.substring(0, colon);
							try {
								port = Integer.parseInt(s.substring(colon + 1));
							} catch (NumberFormatException e) {
								port = Discovery.DEFAULT_PORT;
							}
						}
						if (!host.isEmpty()) probeManual(host, port);
					}
				})
				.setNegativeButton("취소", null));
	}

	private void probeManual(final String host, final int port) {
		final Network wifi = Discovery.wifi(this);
		if (wifi == null) {
			say("Wi-Fi 에 연결되어 있지 않습니다.");
			return;
		}
		say(host + " 확인 중…");
		new Thread(new Runnable() {
			@Override
			public void run() {
				final Discovery.Found f = Discovery.probe(wifi, host, port, 2500);
				ui.post(new Runnable() {
					@Override
					public void run() {
						if (f == null) {
							say(host + ":" + port + " 에서 vpnshare 를 찾지 못했습니다.");
							return;
						}
						List<Discovery.Found> next = new ArrayList<>();
						for (Discovery.Found x : found) if (!x.macId.equals(f.macId)) next.add(x);
						next.add(0, f);
						found = next;
						say("'" + f.macName + "' 맥북을 찾았습니다.");
						renderList();
						if (store.find(f.macId) == null) pair(f);
						else scan();
					}
				});
			}
		}).start();
	}

	// ------------------------------------------------------------------ 등록 (처음 한 번)

	private void pair(final Discovery.Found f) {
		if (busy) return;
		final Network wifi = Discovery.wifi(this);
		if (wifi == null) {
			say("Wi-Fi 에 연결되어 있지 않습니다.");
			return;
		}
		busy = true;
		final String code = String.format("%06d", new SecureRandom().nextInt(1000000));
		show(new AlertDialog.Builder(this)
				.setTitle("맥북에서 [허용]을 눌러 주세요")
				.setMessage("'" + f.macName + "' 맥북 화면에 확인 창이 떴습니다.\n\n"
						+ "코드   " + code.substring(0, 3) + " " + code.substring(3) + "\n\n"
						+ "맥북에 보이는 코드가 위와 같으면 맥북에서 [허용]을 누르세요. (60초 안에)")
				.setCancelable(false)
				.setNegativeButton("닫기", null));
		say("맥북의 허용을 기다리는 중…");
		new Thread(new Runnable() {
			@Override
			public void run() {
				Peer got = null;
				Exception err = null;
				try {
					got = Api.pair(wifi, f.host, f.port, store.deviceId(), store.deviceName(), code);
					store.save(got);
				} catch (Exception e) {
					err = e;
				}
				final Peer m = got;
				final Exception error = err;
				ui.post(new Runnable() {
					@Override
					public void run() {
						busy = false;
						if (dialog != null) dialog.dismiss();
						if (m == null) {
							say("등록 실패: " + Api.explain(error));
							return;
						}
						verified.add(m.id);
						asked.add(m.id);
						say("등록 완료. 이어서 연결합니다…");
						Toast.makeText(MainActivity.this, "'" + m.name + "' 등록 완료", Toast.LENGTH_SHORT).show();
						renderList();
						// 성공 결과를 잠깐 보여 준 뒤 자동으로 다음 단계(연결)로 넘어간다
						ui.postDelayed(new Runnable() {
							@Override
							public void run() {
								connect(m);
							}
						}, 1000);
					}
				});
			}
		}).start();
	}

	// ------------------------------------------------------------------ 연결

	private void connect(final Peer m) {
		if (busy) return;
		final Network wifi = Discovery.wifi(this);
		if (wifi == null) {
			say("Wi-Fi 에 연결되어 있지 않습니다.");
			return;
		}
		busy = true;
		say("서로 인증하는 중…");
		new Thread(new Runnable() {
			@Override
			public void run() {
				Exception err = null;
				try {
					String challenge = Api.verifyMac(wifi, m, store.deviceId()); // 폰이 맥북을 확인
					Api.proveDevice(wifi, m, store.deviceId(), challenge);       // 맥북이 폰을 확인
				} catch (Exception e) {
					err = e;
				}
				final Exception error = err;
				ui.post(new Runnable() {
					@Override
					public void run() {
						busy = false;
						if (error != null) {
							verified.remove(m.id);
							say("연결 실패: " + Api.explain(error));
							renderList();
							return;
						}
						Intent prep = VpnService.prepare(MainActivity.this);
						if (prep != null) {
							pendingVpn = m;
							say("안드로이드의 VPN 연결 요청 창에서 [확인]을 눌러 주세요.");
							startActivityForResult(prep, REQ_VPN);
						} else {
							startVpn(m);
						}
					}
				});
			}
		}).start();
	}

	private void startVpn(Peer m) {
		say("인증 완료. 연결하는 중…");
		State.setWanted(this, m.id);
		TProxyService.start(this, m, store.deviceId());
		ui.postDelayed(new Runnable() {
			@Override
			public void run() {
				if (State.live(MainActivity.this) != null && vpnActive()) {
					say("연결됐습니다.");
				} else {
					say("연결을 시작하지 못했습니다. 다시 시도해 주세요.");
				}
				refresh();
			}
		}, 2000);
	}

	@Override
	protected void onActivityResult(int requestCode, int resultCode, Intent data) {
		super.onActivityResult(requestCode, resultCode, data);
		if (requestCode != REQ_VPN) return;
		Peer m = pendingVpn;
		pendingVpn = null;
		if (resultCode == RESULT_OK && m != null) {
			startVpn(m);
		} else {
			say("VPN 연결을 허용해야 사용할 수 있습니다.");
		}
	}

	// ------------------------------------------------------------------ 업데이트

	private void checkUpdate(final boolean byUser) {
		final String now = currentVersion();
		if (byUser) versionText.setText("버전 v" + now + " · 업데이트 확인 중…");
		final Network wifi = Discovery.wifi(this);
		List<Peer> macs = store.macs();
		final Peer via = macs.isEmpty() ? null : macs.get(0);
		new Thread(new Runnable() {
			@Override
			public void run() {
				String latest = null;
				boolean failed = false;
				try {
					latest = Updater.latest(wifi, via);
					store.setLastUpdateCheck(System.currentTimeMillis());
				} catch (Exception e) {
					failed = true;
				}
				final String v = latest;
				final boolean fail = failed;
				ui.post(new Runnable() {
					@Override
					public void run() {
						if (fail) {
							versionText.setText("버전 v" + now + (byUser ? " · 확인 실패 (GitHub 에 닿지 않음. 연결한 뒤 다시 시도)" : ""));
						} else if (v != null && Updater.compare(v, now) > 0) {
							versionText.setText("버전 v" + now + " · 새 버전 v" + v + " 있음");
							offerUpdate(now, v);
						} else {
							versionText.setText("버전 v" + now + " · 최신 버전입니다");
						}
					}
				});
			}
		}).start();
	}

	private void offerUpdate(String now, final String v) {
		show(new AlertDialog.Builder(this)
				.setTitle("새 버전이 있습니다")
				.setMessage("v" + now + " → v" + v + "\n\n[받기]를 누르면 브라우저에서 설치 파일을 받습니다. "
						+ "받은 파일을 열어 설치하면 되고, 등록한 맥북과 설정은 그대로 남습니다.")
				.setPositiveButton("받기", new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface d, int w) {
						try {
							startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(Updater.apkUrl(v))));
						} catch (RuntimeException e) {
							say("브라우저를 열 수 없습니다.");
						}
					}
				})
				.setNegativeButton("나중에", null));
	}
}
