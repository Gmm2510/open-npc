package opennpc.test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * A stand-in AI on this PC: OpenAI-style chat completions with tools, and (optionally) the wait door, the way a voice
 * app serves it. reply: the question's user text -> what to do and say. No network, no cost.
 */
final class StandIn implements AutoCloseable {
	record Reply(String action, String text, JsonObject args) {
		Reply(String action, String text) { this(action, text, new JsonObject()); }
	}

	final List<JsonObject> seen = new CopyOnWriteArrayList<>();
	/** Game events the mod sent (POST /v1/events), with the time each arrived. Only with events on and a call. */
	final List<JsonObject> events = new CopyOnWriteArrayList<>();
	private volatile boolean eventsOn = false;
	static final String KEY = "standin-events";
	private final HttpServer server;
	private final boolean door;
	private final Function<String, Reply> reply;
	private final Object lock = new Object();
	private int words = 0;
	private boolean call = false;
	private String name = null;   // her name on the wait door (null: none, as before)

	private StandIn(boolean door, Function<String, Reply> reply) throws IOException {
		this.door = door;
		this.reply = reply;
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "stand-in AI"); t.setDaemon(true); return t; }));
		this.server.createContext("/v1/", this::handle);
		this.server.start();
		OpenNpcTestMod.cleanup.add(this::close);
	}

	static StandIn start(boolean door, Function<String, Reply> reply) {
		try { return new StandIn(door, reply); } catch (IOException e) { throw new RuntimeException(e); }
	}

	String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"; }

	void speak() { synchronized (lock) { words++; lock.notifyAll(); } }

	void setCall(boolean v) { synchronized (lock) { call = v; lock.notifyAll(); } }

	/** The door hands out an events key during a call (an app that takes game events). */
	void setEvents(boolean v) { synchronized (lock) { eventsOn = v; lock.notifyAll(); } }

	/** The companion picked in the app (null: the door gives no name). A door that is waiting answers at once. */
	void setName(String v) { synchronized (lock) { name = v; lock.notifyAll(); } }

	private int parked = 0;

	/** A door question is waiting right now, so a new name is answered at once. (A name set in the moment between two questions is
	 * only seen when the next one's wait runs out, up to 25 seconds later.) */
	boolean parked() { synchronized (lock) { return parked > 0; } }

	private void handle(HttpExchange x) throws IOException {
		String path = x.getRequestURI().getPath();
		try {
			if (x.getRequestMethod().equals("GET") && path.equals("/v1/wait")) { waitDoor(x); return; }
			if (x.getRequestMethod().equals("GET") && path.equals("/v1/models")) { send(x, 200, "{\"data\":[{\"id\":\"stand-in\"}]}"); return; }
			if (x.getRequestMethod().equals("POST") && path.equals("/v1/chat/completions")) { chat(x); return; }
			if (x.getRequestMethod().equals("POST") && path.equals("/v1/events")) { events(x); return; }
			send(x, 404, "{}");
		} catch (Exception e) {
			send(x, 500, "{}");
		}
	}

	private void waitDoor(HttpExchange x) throws IOException {
		if (!door) { send(x, 404, "{}"); return; }
		Map<String, String> q = query(x.getRequestURI());
		boolean has = q.containsKey("since");
		int since = has ? Integer.parseInt(q.get("since")) : -1;
		boolean was = "1".equals(q.get("call"));
		long ms = Math.min(25000, q.containsKey("ms") ? Long.parseLong(q.get("ms")) : 25000);
		long until = System.currentTimeMillis() + ms;
		String body;
		synchronized (lock) {
			String startName = name;
			parked++;
			try {
				while (has && words <= since && call == was && java.util.Objects.equals(name, startName) && System.currentTimeMillis() < until) {
					try { lock.wait(Math.max(1, until - System.currentTimeMillis())); } catch (InterruptedException e) { break; }
				}
			} finally {
				parked--;
			}
			JsonObject b = new JsonObject();
			b.addProperty("call", call);
			b.addProperty("words", words);
			if (name != null) b.addProperty("name", name);
			if (call && eventsOn) b.addProperty("obs", KEY);
			body = b.toString();
		}
		send(x, 200, body);
	}

	private void events(HttpExchange x) throws IOException {
		JsonObject j = JsonParser.parseString(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
		if (!eventsOn) { send(x, 404, "{}"); return; }
		boolean ok; synchronized (lock) { ok = call && j.has("key") && KEY.equals(j.get("key").getAsString()); }
		if (!ok) { send(x, 403, "{}"); return; }
		for (var e : j.getAsJsonArray("events")) { JsonObject o = e.getAsJsonObject().deepCopy(); o.addProperty("arrived", System.currentTimeMillis() / 1000.0); events.add(o); }
		send(x, 200, "{\"acked\":[]}");
	}

	private void chat(HttpExchange x) throws IOException {
		JsonObject j = JsonParser.parseString(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
		seen.add(j);
		StringBuilder user = new StringBuilder();
		for (var m : j.getAsJsonArray("messages")) if (m.getAsJsonObject().get("role").getAsString().equals("user")) user.append(m.getAsJsonObject().get("content").getAsString()).append('\n');
		Reply r = reply.apply(user.toString());
		JsonObject msg = new JsonObject();
		msg.addProperty("role", "assistant");
		if (r.text() != null) msg.addProperty("content", r.text());
		if (r.action() != null) {
			JsonObject args = new JsonObject();
			args.addProperty("action", r.action());
			args.add("args", r.args() == null ? new JsonObject() : r.args());
			JsonObject fn = new JsonObject();
			fn.addProperty("name", "act");
			fn.addProperty("arguments", args.toString());
			JsonObject call = new JsonObject();
			call.addProperty("id", "c" + seen.size());
			call.addProperty("type", "function");
			call.add("function", fn);
			JsonArray calls = new JsonArray();
			calls.add(call);
			msg.add("tool_calls", calls);
		}
		JsonObject choice = new JsonObject();
		choice.addProperty("index", 0);
		choice.add("message", msg);
		choice.addProperty("finish_reason", r.action() != null ? "tool_calls" : "stop");
		JsonArray choices = new JsonArray();
		choices.add(choice);
		JsonObject res = new JsonObject();
		res.add("choices", choices);
		send(x, 200, res.toString());
	}

	private static Map<String, String> query(URI u) {
		Map<String, String> m = new HashMap<>();
		String q = u.getRawQuery();
		if (q == null) return m;
		for (String p : q.split("&")) { int i = p.indexOf('='); if (i > 0) m.put(p.substring(0, i), p.substring(i + 1)); }
		return m;
	}

	private static void send(HttpExchange x, int code, String body) throws IOException {
		byte[] b = body.getBytes(StandardCharsets.UTF_8);
		x.getResponseHeaders().set("Content-Type", "application/json");
		x.sendResponseHeaders(code, b.length);
		x.getResponseBody().write(b);
		x.close();
	}

	@Override
	public void close() {
		server.stop(0);
	}
}
