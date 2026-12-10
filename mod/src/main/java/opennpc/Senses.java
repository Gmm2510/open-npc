package opennpc;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.DisplayInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import opennpc.brain.Brain;
import opennpc.entity.CompanionEntity;
import opennpc.jobs.Fight;
import org.jspecify.annotations.Nullable;

/**
 * What she notices in the game, as game events for an app that takes them (Brain.events): the moments a friend playing along
 * would notice, each a kind and plain details in words that fit any game. This file is the only place that knows what they
 * mean in Minecraft.
 *
 *   health_band      his or her health dropping to low (under 40%) or critical (under 20%)
 *   threat_started   a monster going for him or for her (it targets or hits one of them); threat_ended when the fight is won or
 *                    over (with how low they got)
 *   died / revived   his death, hers, and her coming back
 *   friendly_hit     he hit her
 *   mishap           a fall, fire, an explosion or drowning that cost him more than 15% of his health
 *   place            a dimension or a biome they reach for the first time in this world
 *   loot             a rare thing he picked up (diamonds, netherite, an elytra...)
 *   milestone        an advancement he earned (the ones the game announces), every 10th experience level
 *   goal_*           a job he gave her started, worked, or couldn't be done
 *   player_idle      he hasn't moved for a minute (an app may talk less; never a reason to talk)
 *   weather          a thunderstorm started
 *
 * It also follows the player's settings for what she does on her own, when an app gives them (Brain.dial): "assist" (she
 * joins a fight a monster starts with him), "free" (she also goes after monsters closing in on him), "carry" (she fights
 * harder). Without an app's settings she does what she always did: she fights back when something hits her.
 */
final class Senses {
	private final CompanionManager m;
	private final MinecraftServer server;
	private final java.util.function.Supplier<Brain> brain;
	private final CompanionManager.State state;
	private final Runnable save;

	private final Map<String, String> bands = new HashMap<>();
	private final Map<String, Long> bandAt = new HashMap<>();
	private @Nullable Fight fightJob = null;
	private final class FightState { final Map<UUID, Mob> foes = new LinkedHashMap<>(); String what; double minP = 1, minH = 1; long quietSince = 0; boolean herDied = false; }
	private @Nullable FightState fight = null;
	private final Map<String, Integer> pickedUp = new HashMap<>();
	private Set<String> doneAdvancements = null;
	private int lastLevelMark = -1;
	private @Nullable String orderedTask = null;
	private Vec3 idlePos = null;
	private long idleSince = 0;
	private boolean idleSent = false;
	private boolean thunder = false;
	private @Nullable String lastBiome = null;
	private long ticks = 0;

	Senses(CompanionManager m, MinecraftServer server, java.util.function.Supplier<Brain> brain, CompanionManager.State state, Runnable save) {
		this.m = m; this.server = server; this.brain = brain; this.state = state; this.save = save;
	}

	private void send(String k, JsonObject f) { Brain b = brain.get(); if (b != null) b.events.send(k, f); }
	private static @Nullable Integer whole(@Nullable String n) {
		try { return n == null ? null : Integer.valueOf(n); } catch (NumberFormatException e) { return null; }
	}

	private static JsonObject o(Object... kv) {
		JsonObject j = new JsonObject();
		for (int i = 0; i + 1 < kv.length; i += 2) {
			Object v = kv[i + 1];
			if (v == null) continue;
			if (v instanceof Number n) j.addProperty((String) kv[i], n);
			else if (v instanceof Boolean b) j.addProperty((String) kv[i], b);
			else j.addProperty((String) kv[i], v.toString());
		}
		return j;
	}
	private static double r2(double v) { return Math.round(v * 100) / 100.0; }
	private static double ratio(LivingEntity e) { return e == null || e.getMaxHealth() <= 0 ? 1 : Math.max(0, e.getHealth() / e.getMaxHealth()); }
	static String nameOf(Entity e) { return e.getType().getDescription().getString(); }
	private static String plain(String path) { return path.replace('_', ' '); }

	// ---------------------------------------------------------------- once per tick

	void tick(@Nullable ServerPlayer owner, @Nullable CompanionEntity c) {
		ticks++;
		if (owner == null) return;
		if (ticks % 10 == 0) {
			// (no health news for someone who is dead: his death screen is not "nearly dead")
			if (owner.isAlive()) watchHealth("player", owner);
			if (c != null && c.isAlive()) watchHealth("her", c);
			if (owner.isAlive()) watchFoes(owner, c);
			watchFight(owner, c);
			followSettings(owner, c);
		}
		if (ticks % 40 == 0) { watchBiome(owner); watchIdle(owner); watchWeather(owner); }
		if (ticks % 20 == 0) watchPickups(owner);
		if (ticks % 100 == 0) { watchAdvancements(owner); watchLevel(owner); }
	}

	// ---------------------------------------------------------------- health and fights

	private static String bandOf(double r, String was) {
		if (r < 0.2 || ("critical".equals(was) && r < 0.25)) return "critical";
		if (r < 0.4 || (("low".equals(was) || "critical".equals(was)) && r < 0.45)) return "low";
		return "ok";
	}

	private void watchHealth(String who, LivingEntity e) {
		double r = ratio(e);
		if (fight != null) { if (who.equals("player")) fight.minP = Math.min(fight.minP, r); else fight.minH = Math.min(fight.minH, r); }
		String was = bands.getOrDefault(who, "ok"), b = bandOf(r, was);
		if (b.equals(was)) return;
		bands.put(who, b);
		boolean worse = b.equals("critical") || (b.equals("low") && was.equals("ok"));
		long now = System.currentTimeMillis();
		if (worse && (b.equals("critical") || now - bandAt.getOrDefault(who, 0L) > 10000)) {
			bandAt.put(who, now);
			send("health_band", o("who", who, "band", b, "hp", r2(r)));
		}
	}

	private static double stakesOf(Mob mob) { return mob.getMaxHealth() >= 30 ? 0.7 : 0.3; }

	private void foeJoined(Mob mob, String target, @Nullable ServerPlayer owner, @Nullable CompanionEntity c) {
		String id = mob.getType().toString();
		if (fight == null) {
			Set<String> seen = state.seenFoes();
			boolean first = seen.add(id);
			if (first) save.run();
			fight = new FightState();
			fight.what = nameOf(mob);
			fight.minP = owner != null ? ratio(owner) : 1;
			fight.minH = c != null ? ratio(c) : 1;
			send("threat_started", o("who", "foe", "id", id, "what", fight.what, "target", target, "stakes", stakesOf(mob), "first", first));
		} else if (!fight.foes.containsKey(mob.getUUID())) {
			send("threat_changed", o("who", "foe", "id", id, "what", nameOf(mob), "n", fight.foes.size() + 1));
		}
		fight.foes.put(mob.getUUID(), mob);
	}

	/** A monster nearby going for him or for her starts a fight (or joins it), before any hit lands. */
	private void watchFoes(ServerPlayer owner, @Nullable CompanionEntity c) {
		for (Mob mob : owner.level().getEntitiesOfClass(Mob.class, owner.getBoundingBox().inflate(24), x -> x instanceof Enemy && x.isAlive())) {
			LivingEntity t = mob.getTarget();
			if (t == owner) foeJoined(mob, "player", owner, c);
			else if (c != null && t == c) foeJoined(mob, "her", owner, c);
		}
	}

	private void watchFight(ServerPlayer owner, @Nullable CompanionEntity c) {
		if (fight == null) return;
		int alive = 0, fighting = 0;
		for (Mob mob : fight.foes.values()) {
			boolean near = mob.isAlive() && !mob.isRemoved() && mob.level() == owner.level() && mob.distanceTo(owner) < 48;
			if (!near) continue;
			alive++;
			LivingEntity t = mob.getTarget();
			if (t == owner || (c != null && t == c)) fighting++;
		}
		if (alive > 0 && fighting > 0) { fight.quietSince = 0; return; }
		long now = System.currentTimeMillis();
		if (alive > 0) {
			if (fight.quietSince == 0) fight.quietSince = now;
			if (now - fight.quietSince < 5000) return;
		}
		send("threat_ended", o("outcome", alive == 0 ? "won" : "ended", "what", fight.what, "n", fight.foes.size(), "min_hp", r2(fight.minP), "min_hp_her", fight.herDied ? null : r2(fight.minH)));
		fight = null;
	}

	/** Any living thing took damage (after it happened). */
	void damaged(LivingEntity who, DamageSource source, float amount, @Nullable ServerPlayer owner, @Nullable CompanionEntity c) {
		boolean isOwner = owner != null && who == owner, isHer = c != null && who == c;
		if (!isOwner && !isHer) return;
		Entity by = source.getEntity();
		if (by instanceof Mob mob && by instanceof Enemy && mob.isAlive()) foeJoined(mob, isOwner ? "player" : "her", owner, c);
		if (isOwner && amount > 0 && amount / Math.max(1, owner.getMaxHealth()) > 0.15) {
			String what = source.is(DamageTypeTags.IS_FALL) ? "fall" : source.is(DamageTypeTags.IS_FIRE) ? "fire" : source.is(DamageTypeTags.IS_EXPLOSION) ? "explosion" : source.is(DamageTypeTags.IS_DROWNING) ? "drowning" : null;
			if (what != null) send("mishap", o("who", "player", "what", what, "hp", r2(ratio(owner))));
		}
		// ("assist": a monster that goes for him, she goes for)
		if (isOwner && c != null && by instanceof LivingEntity le && Fight.fightable(le)) assist(c, le);
	}

	private long friendlyAt = 0;
	/** He hit her (his hits don't hurt her, but she notices). */
	void ownerHitHer() {
		long now = System.currentTimeMillis();
		if (now - friendlyAt < 10000) return;
		friendlyAt = now;
		send("friendly_hit", o("by", "player"));
	}

	void ownerDied(ServerPlayer p, DamageSource source) {
		Entity by = source.getEntity();
		String byName = by != null ? nameOf(by) : (fight != null ? fight.what : null);
		fight = null; bands.remove("player");
		send("died", o("who", "player", "where", placeName(p), "by", byName));
	}

	void companionDied(CompanionEntity c, DamageSource source) {
		Entity by = source.getEntity();
		if (fight != null) fight.herDied = true;
		bands.remove("her");
		send("died", o("who", "her", "where", c.level() instanceof ServerLevel ? placeName(c) : null, "by", by != null ? nameOf(by) : (fight != null ? fight.what : null)));
	}

	/** She came back after dying (on her own, a moment later). */
	void companionBack() { send("revived", o("who", "her", "by", "self")); }

	// ---------------------------------------------------------------- places

	static String dimensionName(Level level) {
		if (level.dimension() == Level.NETHER) return "the Nether";
		if (level.dimension() == Level.END) return "the End";
		if (level.dimension() == Level.OVERWORLD) return "the Overworld";
		return plain(level.dimension().identifier().getPath());
	}

	private static String biomeName(Entity e) {
		try {
			BlockPos pos = e.blockPosition();
			return e.level().getBiome(pos).unwrapKey().map(k -> plain(k.identifier().getPath())).orElse(null);
		} catch (Exception ex) { return null; }
	}

	private static String placeName(Entity e) { String b = biomeName(e); return b != null ? b : dimensionName(e.level()); }

	void levelChanged(ServerPlayer p) {
		String name = dimensionName(p.level());
		boolean first = state.places().add("dim:" + name);
		if (first) save.run();
		send("place", o("what", name, "first", first, "inside", false));
	}

	private void watchBiome(ServerPlayer p) {
		String b = biomeName(p);
		if (b == null || b.equals(lastBiome)) return;
		boolean firstSeen = lastBiome == null;
		lastBiome = b;
		if (firstSeen) { state.places().add("biome:" + b); return; }   // (where he is when it starts watching isn't news)
		if (state.places().add("biome:" + b)) { save.run(); send("place", o("what", b, "first", true, "inside", false)); }
	}

	// ---------------------------------------------------------------- finds, advancements, levels

	private static final Map<Item, Double> RARE = new LinkedHashMap<>();
	static {
		RARE.put(Items.DIAMOND, 0.6); RARE.put(Items.EMERALD, 0.4); RARE.put(Items.ANCIENT_DEBRIS, 0.9); RARE.put(Items.NETHERITE_SCRAP, 0.8);
		RARE.put(Items.NETHERITE_INGOT, 0.9); RARE.put(Items.ELYTRA, 0.95); RARE.put(Items.TOTEM_OF_UNDYING, 0.9); RARE.put(Items.ENCHANTED_GOLDEN_APPLE, 0.95);
		RARE.put(Items.GOLDEN_APPLE, 0.6); RARE.put(Items.NETHER_STAR, 0.95); RARE.put(Items.HEART_OF_THE_SEA, 0.8); RARE.put(Items.TRIDENT, 0.8);
		RARE.put(Items.ENCHANTED_BOOK, 0.6); RARE.put(Items.SADDLE, 0.6); RARE.put(Items.NAME_TAG, 0.6); RARE.put(Items.DIAMOND_SWORD, 0.6);
		RARE.put(Items.DIAMOND_PICKAXE, 0.6); RARE.put(Items.DRAGON_EGG, 0.95); RARE.put(Items.SHULKER_SHELL, 0.7); RARE.put(Items.ECHO_SHARD, 0.7);
	}

	/** What he picked up, from the game's own count of picked-up items (crafting something isn't finding it). */
	private void watchPickups(ServerPlayer p) {
		for (Map.Entry<Item, Double> e : RARE.entrySet()) {
			int n = p.getStats().getValue(Stats.ITEM_PICKED_UP, e.getKey());
			String key = e.getKey().toString();
			Integer was = pickedUp.put(key, n);
			if (was != null && n > was) send("loot", o("what", e.getKey().getDefaultInstance().getHoverName().getString(), "rare", e.getValue(), "n", n - was));
		}
	}

	// The game's advancement display differs by Minecraft version, so two of its parts are looked up by name: up to 26.2
	// shouldAnnounceChat() and getTitle(); from 26.3, where it is a record, announceToChat() and title(). Looked up when the
	// mod starts, so a version where neither name fits stops the in-game tests instead of going quiet.
	private static final java.lang.reflect.Method ANNOUNCES = displayPart(boolean.class, "shouldAnnounceChat", "announceToChat");
	private static final java.lang.reflect.Method TITLE = displayPart(net.minecraft.network.chat.Component.class, "getTitle", "title");

	private static java.lang.reflect.Method displayPart(Class<?> type, String... names) {
		for (String n : names) {
			try {
				java.lang.reflect.Method m = DisplayInfo.class.getMethod(n);
				if (type.isAssignableFrom(m.getReturnType())) return m;
			} catch (NoSuchMethodException e) {
				// (the other version's name)
			}
		}
		throw new ExceptionInInitializerError("DisplayInfo has no " + String.join(" or ", names) + " giving " + type.getSimpleName());
	}

	private void watchAdvancements(ServerPlayer p) {
		Set<String> now = new HashSet<>();
		List<String> fresh = new java.util.ArrayList<>();
		for (AdvancementHolder h : server.getAdvancements().getAllAdvancements()) {
			DisplayInfo d = h.value().display().orElse(null);
			try {
				if (d == null || !(boolean) ANNOUNCES.invoke(d) || h.value().isRoot()) continue;
				if (!p.getAdvancements().getOrStartProgress(h).isDone()) continue;
				String id = h.id().toString();
				now.add(id);
				if (doneAdvancements != null && !doneAdvancements.contains(id)) fresh.add(((net.minecraft.network.chat.Component) TITLE.invoke(d)).getString());
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException(e);
			}
		}
		doneAdvancements = now;   // (the first look only learns what he already had)
		for (String title : fresh) send("milestone", o("what", "advancement", "name", title, "first", true));
	}

	private void watchLevel(ServerPlayer p) {
		int mark = p.experienceLevel / 10;
		if (lastLevelMark >= 0 && mark > lastLevelMark && mark > 0) send("milestone", o("what", "level", "level", mark * 10, "first", true));
		lastLevelMark = mark;
	}

	// ---------------------------------------------------------------- jobs he gave her

	/** A job event from her body; one he asked for goes out as a goal (started, worked, couldn't be done). */
	void taskEvent(String event, Map<String, String> data, @Nullable CompanionEntity c) {
		String task = data.getOrDefault("task", "");
		if (event.equals("task_started")) {
			boolean ordered = c != null && c.job() != null && c.job().byPlayer;
			orderedTask = ordered ? task : null;
			if (ordered) send("goal_started", o("action", task));
		} else if ((event.equals("task_progress") || event.equals("task_status")) && task.equals(orderedTask)) {
			// (how far along a long job is, in her own words and in numbers, so what an app says about it is true)
			send("goal_progress", o("action", task, "progress", data.get("progress"), "done", whole(data.get("done")), "total", whole(data.get("total")), "part", data.get("part")));
		} else if ((event.equals("task_done") || event.equals("task_failed")) && task.equals(orderedTask)) {
			orderedTask = null;
			send(event.equals("task_done") ? "goal_succeeded" : "goal_failed", o("action", task, "result", data.get("result"), "why", data.get("reason")));
		} else if (event.equals("task_stopped") && task.equals(orderedTask)) {
			orderedTask = null;
			send("goal_stopped", o("action", task));   // (he told her to stop or gave her something else: the job is over, nothing went wrong)
		}
	}

	// ---------------------------------------------------------------- him idle, the weather

	private void watchIdle(ServerPlayer p) {
		Vec3 pos = p.position();
		long now = System.currentTimeMillis();
		if (idlePos != null && pos.distanceTo(idlePos) < 1.5) {
			if (idleSince == 0) idleSince = now;
			if (!idleSent && now - idleSince > 60000) { idleSent = true; send("player_idle", o("seconds", 60)); }
		} else { idlePos = pos; idleSince = 0; idleSent = false; }
	}

	private void watchWeather(ServerPlayer p) {
		boolean t = p.level().isThundering();
		if (t && !thunder) send("weather", o("what", "thunderstorm"));
		thunder = t;
	}

	// ---------------------------------------------------------------- the player's settings for what she does on her own

	private void assist(CompanionEntity c, LivingEntity foe) {
		Brain b = brain.get();
		String ini = b == null ? null : b.dial("initiative"), help = b == null ? null : b.dial("help");
		if (ini == null || ini.equals("orders") || "handsoff".equals(help)) return;   // (no settings, or "only what I ask": as always)
		if (c.mode() == CompanionEntity.Mode.STAY || !c.isAlive()) return;
		if (c.job() instanceof Fight || (c.job() != null && c.job().byPlayer)) return;
		if (c.startJob(new Fight(c, false, foe, false))) carry(c);
	}

	private void carry(CompanionEntity c) {
		Brain b = brain.get();
		if (b != null && "carry".equals(b.dial("help"))) c.addEffect(new MobEffectInstance(MobEffects.STRENGTH, 20 * 30, 0));
	}

	/** "Takes on danger too": a monster closing in on him, she goes after first. */
	private void followSettings(ServerPlayer owner, @Nullable CompanionEntity c) {
		Brain b = brain.get();
		if (c == null || b == null || !"free".equals(b.dial("initiative")) || "handsoff".equals(b.dial("help"))) return;
		if (!c.isAlive() || c.mode() == CompanionEntity.Mode.STAY || c.job() instanceof Fight || (c.job() != null && c.job().byPlayer)) return;
		LivingEntity best = null; double bestD = 10;
		for (LivingEntity e : owner.level().getEntitiesOfClass(LivingEntity.class, owner.getBoundingBox().inflate(10), e -> Fight.fightable(e))) {
			double d = e.distanceTo(owner);
			if (d < bestD) { best = e; bestD = d; }
		}
		if (best != null && c.startJob(new Fight(c, false, best, false))) { carry(c); OpenNpc.LOG.info("[Open NPC] goes after {} on her own", nameOf(best)); }
	}

	/** The quests he has going: Minecraft has none, so nothing (the "objectives" event is for games with quests). */
	void eventsOn() {}
}
