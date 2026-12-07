package opennpc.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Game events, as they happen, for an app that takes them: during a call, an app whose wait door hands out an events key
 * ("obs") gets what happens in the game right away (POST address/events: {key, events}), so it can react without waiting
 * for anyone to talk. Each event is a kind and plain details (who, what, ...), in words that fit any game; no AI is asked
 * for them. Apps without the key get none. Plain Java with Gson, nothing game-specific: the same lane any mod can use.
 *
 * Threads: {@link #send} and {@link #tick} on the game's main thread; the HTTP calls finish on it through {@code main}.
 */
public final class Events {
	/** Kinds that go out at once; the rest wait a moment so ones that come together go together. */
	static final Set<String> URGENT = Set.of("died", "revived", "health_band", "threat_started");
	static final int MAX_WAITING = 32;

	private final HttpClient http;
	private final Executor main;
	private final String url;
	private final String key;
	private final Consumer<String> log;

	// main thread only
	private volatile String obsKey = null;
	private volatile String doorKey = null;   // (the key the door last gave, on the door's thread: a change starts a session)
	private volatile boolean call = false;
	private String epoch = newEpoch();
	private int seq = 0;
	private final List<JsonObject> pend = new ArrayList<>();
	private boolean busy = false;
	private long dueAt = 0;          // ms; 0 = nothing due
	private int misses = 0;
	/** Runs on the main thread when an app's call starts taking events (send what's true now, like the quests). */
	public Runnable onOn = () -> {};
	/** Who the player is in the game, for the first event of each session (an app keeps memories per character). */
	public java.util.function.Supplier<String> player = () -> null;

	public Events(HttpClient http, Executor main, String url, String key, Consumer<String> log) {
		this.http = http;
		this.main = main;
		this.url = url == null ? "" : url.trim().replaceAll("/+$", "");
		this.key = key == null ? "" : key;
		this.log = log;
	}

	private static String newEpoch() { return Long.toHexString(System.currentTimeMillis() / 1000) + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x10000)); }

	/** True while an app's call takes game events. */
	public boolean on() { String k = obsKey; return k != null && call && k.equals(doorKey); }   // (a new key: off until its session starts)

	/** From the wait door's answer (any thread): the call, and the events key if the app gives one. */
	public void door(boolean nowCall, String keyOrNull) {
		String k = nowCall && keyOrNull != null && !keyOrNull.isBlank() ? keyOrNull : null;
		call = nowCall;
		if (!java.util.Objects.equals(k, doorKey)) {
			doorKey = k;
			main.execute(() -> {
				// (a new call is a new session for the app: it starts with session_start, and nothing from the last call goes.
				// The key is only taken here, after the restart: taken on the door's thread, a moment that came up before the
				// restart ran was wiped by it, and a death could be lost)
				restart();
				obsKey = k;
				if (k != null) { log.accept("the app takes game events: they go as they happen"); onOn.run(); }
			});
		}
	}

	/** A new game session (a new world, a load): numbers start over, nothing from before goes out. */
	public void restart() { epoch = newEpoch(); seq = 0; pend.clear(); dueAt = 0; }

	/** Something happened in the game. k: the kind; f: the details (who, what, ...). Nothing is sent without an app's key. */
	public void send(String k, JsonObject f) {
		if (!on()) {
			if (URGENT.contains(k) && k.equals("died")) log.accept(k + " not sent: no app is taking game events");
			return;
		}
		long now = System.currentTimeMillis();
		if (seq == 0) {
			JsonObject s = new JsonObject();
			s.addProperty("v", 1); s.addProperty("k", "session_start"); s.addProperty("seq", ++seq); s.addProperty("epoch", epoch); s.addProperty("t", now / 1000.0);
			String p = player.get();
			if (p != null && !p.isBlank()) s.addProperty("player", p);
			pend.add(s);
		}
		JsonObject e = f == null ? new JsonObject() : f.deepCopy();
		e.addProperty("v", 1); e.addProperty("k", k); e.addProperty("seq", ++seq); e.addProperty("epoch", epoch); e.addProperty("t", now / 1000.0);
		pend.add(e);
		while (pend.size() > MAX_WAITING) pend.remove(0);
		long due = URGENT.contains(k) ? now : now + 150;
		dueAt = dueAt == 0 ? due : Math.min(dueAt, due);
	}

	/** Once per game tick: sends what's due. */
	public void tick() {
		if (pend.isEmpty() || busy || dueAt == 0 || System.currentTimeMillis() < dueAt) return;
		dueAt = 0;
		if (obsKey == null) { pend.clear(); return; }
		List<JsonObject> batch = new ArrayList<>(pend);
		JsonArray arr = new JsonArray();
		for (JsonObject e : batch) arr.add(e);
		JsonObject body = new JsonObject();
		body.addProperty("key", obsKey);
		body.add("events", arr);
		HttpRequest.Builder hb = HttpRequest.newBuilder(URI.create(url + "/events")).timeout(Duration.ofSeconds(5))
			.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
		if (!key.isEmpty()) hb.header("Authorization", "Bearer " + key);
		busy = true;
		http.sendAsync(hb.build(), HttpResponse.BodyHandlers.ofString()).whenComplete((res, err) -> main.execute(() -> {
			busy = false;
			int status = err == null ? res.statusCode() : 0;
			if (status / 100 == 2) {
				pend.removeAll(batch);
				misses = 0;
				if (!pend.isEmpty()) dueAt = System.currentTimeMillis();
				return;
			}
			// (an old call's key: those moments belonged to that call. No such door: this app takes no events.)
			if (status == 403 || status == 404) {
				if (status == 404) log.accept("this app takes no game events");
				obsKey = null; pend.clear(); dueAt = 0;
				return;
			}
			if (++misses > 5) { log.accept("couldn't send game events: " + (err != null ? err.getMessage() : status)); pend.clear(); misses = 0; dueAt = 0; return; }
			dueAt = System.currentTimeMillis() + Math.min(2000L, 250L << misses);
		}));
	}
}
