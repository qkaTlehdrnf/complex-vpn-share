package app.vpnshare;

import org.json.JSONException;
import org.json.JSONObject;

/** 등록(페어링)된 맥북 한 대. */
class Peer {
	String id = "";
	String name = "";
	String token = "";
	String host = "";
	int port = 7899;

	JSONObject toJson() throws JSONException {
		JSONObject o = new JSONObject();
		o.put("id", id);
		o.put("name", name);
		o.put("token", token);
		o.put("host", host);
		o.put("port", port);
		return o;
	}

	static Peer fromJson(JSONObject o) {
		Peer m = new Peer();
		m.id = o.optString("id");
		m.name = o.optString("name");
		m.token = o.optString("token");
		m.host = o.optString("host");
		m.port = o.optInt("port", 7899);
		return m;
	}
}
