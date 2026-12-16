package opennpc.jobs;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import opennpc.OpenNpc;
import opennpc.entity.CompanionEntity;
import org.jspecify.annotations.Nullable;

/**
 * Builds a whole building from a plan (see {@link Plan}), block by block, the way a player would: where the owner is looking,
 * with the front facing him (see {@link Ahead}), she clears what is in the way, and then goes part by part (the floor, the
 * walls, the next floor, the roof, the finishing touches), each part layer by layer, placing the blocks nearest her first.
 *
 * She walks to a spot within reach for each block, takes the block in hand, looks at where it goes and puts it there with a
 * swing. Where nothing she can stand on is close enough (the top of a roof, a lantern under the eaves) she goes up on a
 * little pillar of dirt, the way players do, and takes it down again when she is done there. A block that even that can't
 * reach is put in from where she stands; those are counted and logged.
 *
 * The blocks are free when the owner is in creative mode. Otherwise they come out of her bag, and when she runs out she
 * stops and says what she still needs; told to build again, she carries on with the same building where she left off.
 */
public final class BuildPlan extends Work {
	private enum Phase { SITE, LAND, CLEAR, BUILD, CHECK, FINISH }
	private enum How { NEAR, PILLAR, FAR }

	/** Ticks she takes to aim before each block goes in. */
	static final int AIM = 5;
	static final Set<String> KEEP = Set.of("facing", "half", "type", "axis", "open", "hinge", "hanging", "persistent");

	/** One block to put in the world. */
	private static final class Cell {
		final BlockPos pos;
		/** Where it is in the plan's own numbers (null for the ground she fills in). */
		final @Nullable BlockPos at;
		final BlockState state;
		int stage;
		/** Not part of the plan: ground she fills in under the floor. */
		final boolean extra;
		int waitUntil = 0;
		int tries = 0;

		Cell(BlockPos pos, @Nullable BlockPos at, BlockState state, int stage, boolean extra) {
			this.pos = pos;
			this.at = at;
			this.state = state;
			this.stage = stage;
			this.extra = extra;
		}
	}

	/** One block of the pillar she stands on (and what it cost her, to give back). */
	private record Prop(BlockPos pos, Block block, @Nullable Item item) {}

	private record Rise(Vec3 at, int by) {}

	/**
	 * A building of hers that isn't finished: where it is and how far along. Asked for it again (or to carry on) near it, she
	 * picks up where she left off, after any other job in between. Plain fields, so the world's own file keeps it (opennpc.json,
	 * see CompanionManager): it lasts when she dies, goes through a portal, or the game is closed and opened again.
	 */
	public static final class Spot {
		public String plan = "", title = "", world = "", turn = "NONE";
		/** The lowest corner, and how far the building goes from it in x and z (turned as it stands). */
		public int x, y, z, w, d;
		public int placed, total;

		BlockPos origin() { return new BlockPos(x, y, z); }

		Rotation rotation() {
			try { return Rotation.valueOf(turn); } catch (IllegalArgumentException e) { return Rotation.NONE; }
		}

		/** How far a point is from the building's ground plan (0 on it). */
		public double distance(Vec3 p) {
			double dx = Math.max(Math.max(x - p.x, 0), p.x - (x + w)), dz = Math.max(Math.max(z - p.z, 0), p.z - (z + d));
			return Math.sqrt(dx * dx + dz * dz);
		}

		public Vec3 middle() { return new Vec3(x + w / 2.0, y, z + d / 2.0); }

		Spot copy() {
			Spot s = new Spot();
			s.plan = plan; s.title = title; s.world = world; s.turn = turn;
			s.x = x; s.y = y; s.z = z; s.w = w; s.d = d; s.placed = placed; s.total = total;
			return s;
		}
	}

	/** How close (blocks from its ground plan) the owner, or she, must be for her to carry on with an unfinished building. */
	public static final double REACH = 64;
	/** Her unfinished buildings kept at most, the newest first (the oldest is forgotten). */
	static final int KEPT = 8;
	private static final Map<UUID, List<Spot>> SITES = new HashMap<>();
	/** Told whenever her unfinished buildings change (with the new list), so the world's own file can keep them. */
	public static @Nullable BiConsumer<UUID, List<Spot>> onChange;

	/** The world a level is, as a name the file keeps ("ResourceKey[minecraft:dimension / minecraft:overworld]"). */
	public static String world(Level level) { return String.valueOf(level.dimension()); }

	/** Her unfinished buildings, the newest first (copies). */
	public static List<Spot> unfinished(UUID who) {
		List<Spot> l = new ArrayList<>();
		for (Spot s : SITES.getOrDefault(who, List.of())) l.add(s.copy());
		return l;
	}

	/** The unfinished building nearest a point, close enough to carry on with, in that world (of that plan, unless null). */
	public static @Nullable Spot near(UUID who, String world, Vec3 from, @Nullable String plan) {
		Spot best = null;
		for (Spot s : SITES.getOrDefault(who, List.of())) {
			if (!s.world.equals(world) || (plan != null && !s.plan.equals(plan)) || s.distance(from) >= REACH) continue;
			if (best == null || s.distance(from) < best.distance(from)) best = s;
		}
		return best == null ? null : best.copy();
	}

	/** Her unfinished buildings as the world's file has them (she is back in the world): any she has already stay as they are. */
	public static void restore(UUID who, @Nullable List<Spot> kept) {
		if (kept == null || kept.isEmpty()) return;
		List<Spot> l = SITES.computeIfAbsent(who, k -> new ArrayList<>());
		for (Spot s : kept) {
			if (s == null || s.plan == null || s.plan.isEmpty()) continue;
			if (l.stream().noneMatch(o -> o.plan.equals(s.plan) && o.world.equals(s.world) && o.x == s.x && o.y == s.y && o.z == s.z)) l.add(s.copy());
		}
		while (l.size() > KEPT) l.remove(l.size() - 1);
	}

	/** Forgets every unfinished building (the world is closing: from now on only its file has them). */
	public static void forgetAll() { SITES.clear(); }

	/** Forgets hers (a test of the game closing: only what was written down is left). */
	public static void forget(UUID who) { SITES.remove(who); }

	private static void changed(UUID who) {
		var tell = onChange;
		if (tell != null) tell.accept(who, unfinished(who));
	}

	private final Plan plan;
	private final String freeBlocks;
	private Phase phase = Phase.SITE;
	private @Nullable BlockPos origin;        // the lowest corner (x, z) of the building, at the level of its first layer
	private Rotation turn = Rotation.NONE;
	private final List<Cell> all = new ArrayList<>();
	private final List<Cell> todo = new ArrayList<>();
	private final List<BlockPos> clear = new ArrayList<>();
	private @Nullable Breaker breaker;
	private int total = 0, placed = 0, far = 0, shortBy = 0, checks = 0;
	private boolean resumed = false;   // (the spot is the one a build of hers was stopped on)
	private @Nullable Spot spot;        // (this building on her list of unfinished ones, while it is)
	private @Nullable Survey survey;    // (looking over the land for a spot, a piece at a time)
	private final Set<Long> held = new HashSet<>();   // (the land under the building, kept loaded while she is on it)
	private int landSince = 0, fills = 0;
	private int stageNow = -2;
	private int lastProgress = 0, toldAt = 0;
	private final int limit;

	// the block she is on now, and how she is getting to it
	private @Nullable Cell now;
	private How how = How.NEAR;
	private @Nullable Vec3 stand;
	private int walking = 0, aim = 0, attempts = 0, riseBy = 0, rising = 0, riseWait = 0, downWait = 0, falling = 0, inAir = 0;
	private @Nullable Set<BlockPos> walk;     // where she can walk to from where she stands (worked out when she needs it)
	private int walkAt = 0;
	private boolean farGo = false;
	private @Nullable Cell roseFor;
	private final Set<BlockPos> bad = new HashSet<>();
	private String nearWhy = "", pillarWhy = "";   // (why no spot was found, for the log)
	private final ArrayDeque<Prop> pillar = new ArrayDeque<>();
	private boolean handSaved = false, freeInHand = false;

	public BuildPlan(CompanionEntity c, boolean byPlayer, Plan plan, String freeBlocks) {
		super(c, byPlayer);
		this.plan = plan;
		this.freeBlocks = freeBlocks == null ? "creative" : freeBlocks.trim().toLowerCase();
		this.limit = 20 * 60 * (15 + plan.pieces.size() / 12);
	}

	/** The job for a plan by name. Throws with a plain reason when there is no such plan. */
	public static BuildPlan create(CompanionEntity c, boolean byPlayer, String name, @Nullable Path folder, String freeBlocks) throws Exception {
		return new BuildPlan(c, byPlayer, Plan.load(name, c.level().holderLookup(Registries.BLOCK), folder), freeBlocks);
	}

	/** True when her blocks cost nothing: the setting says so, or the owner is in creative mode. */
	public static boolean freeFor(CompanionEntity c, String setting) {
		String s = setting == null ? "creative" : setting.trim().toLowerCase();
		if (s.equals("yes") || s.equals("true") || s.equals("always")) return true;
		if (s.equals("no") || s.equals("false") || s.equals("never")) return false;
		ServerPlayer o = c.owner();
		return o != null && o.isCreative();
	}

	private boolean free() { return freeFor(c, freeBlocks); }

	@Override
	public String label() { return "building " + plan.title; }

	@Override
	public String progress() {
		return switch (phase) {
			case SITE -> survey != null && survey.chunks() > 9 ? "looking over the land for a spot (" + survey.read() + " of " + survey.chunks() + " pieces of land looked at)" : "looking for a spot";
			case LAND -> "getting the land for it ready";
			case CLEAR -> "clearing the spot" + (clear.size() > 40 || fills > 40 ? " (" + clear.size() + " blocks to dig away" + (fills > 0 ? ", " + fills + " of ground to fill in" : "") + ")" : "") + ", 0 of " + total + " blocks placed";
			default -> {
				String part = stageNow >= 0 && stageNow < plan.stages.size() ? plan.stages.get(stageNow) : stageNow == -1 ? "the ground" : "the last blocks";
				yield "working on " + part + ", " + placed + " of " + total + " blocks placed, " + (total == 0 ? 0 : placed * 100 / total) + "% done";
			}
		};
	}

	@Override
	public boolean keepsGoing() { return true; }

	public String planName() { return plan.name; }
	/** Game ticks she has been at it (20 a second). */
	public int ticksTaken() { return ticks; }
	public int placed() { return placed; }
	public int total() { return total; }
	/** Blocks put in from farther than she can reach. */
	public int far() { return far; }
	/** Blocks of the plan that aren't there at the end. */
	public int shortBy() { return shortBy; }
	public @Nullable BlockPos origin() { return origin; }
	public Rotation turn() { return turn; }

	/** Where each block of the plan goes in the world, once she has her spot. */
	public Map<BlockPos, BlockState> cells() {
		Map<BlockPos, BlockState> m = new LinkedHashMap<>();
		for (Cell t : all) m.put(t.pos, t.state);
		return m;
	}

	// ---------------------------------------------------------------- the job, tick by tick

	/** She goes on with a building when the owner walks off: the land around her keeps running (see {@link Land}). */
	@Override
	public boolean goesOnAlone() { return Land.works(); }

	@Override
	protected Status step(ServerLevel level) {
		if (ticks % 20 == 1) Land.keepRunning(level, c.blockPosition().getX() >> 4, c.blockPosition().getZ() >> 4);
		Status st = work(level);
		if (st != Status.RUNNING) letLandGo(level);
		return st;
	}

	private Status work(ServerLevel level) {
		if (ticks > limit) return giveUp(level, "took too long");
		if (ticks - lastProgress > 20 * 60 * 4) return giveUp(level, "got stuck with " + placed + " of " + total + " blocks placed");
		if (spot != null && ticks % 1200 == 0) keep(level);   // (how far along, now and then: a game cut off without saving loses little)
		switch (phase) {
			case SITE -> {
				// (an unfinished one of this building near the owner: she carries on with it; else a new spot)
				ServerPlayer o = c.owner();
				Vec3 from = o != null && o.level() == level ? o.position() : c.position();
				Spot old = survey == null ? near(c.getUUID(), world(level), from, plan.name) : null;
				if (old != null) {
					origin = old.origin();
					turn = old.rotation();
					resumed = true;
				} else {
					if (survey == null) survey = new Survey(level);
					Boolean found = survey.step(level);
					if (found == null) { lastProgress = ticks; return Status.RUNNING; }   // (still looking the land over)
					if (!found) return fail(survey.why());
					origin = survey.origin;
					turn = survey.turn;
					survey = null;
				}
				askLand(level);
				landSince = ticks;
				phase = Phase.LAND;
				return work(level);   // (land that is loaded already: she starts at once)
			}
			case LAND -> {
				if (!landReady(level)) { lastProgress = ticks; return Status.RUNNING; }
				layout(level);
				keep(level);
				if (!free() && !todo.isEmpty()) {
					// (with none of the blocks at all there is nothing to start on; with some of them she starts, and says what is missing when she runs out)
					Map<Item, Integer> missing = missing();
					int need = 0, lack = 0;
					for (Cell t : todo) if (!t.extra) need += itemsFor(t.state).size();
					for (int n : missing.values()) lack += n;
					if (need > 0 && lack >= need) return fail("has none of the blocks for it: needs " + missingText(missing));
				}
				lastProgress = ticks;
				phase = Phase.CLEAR;
			}
			case CLEAR -> {
				if (breaker != null) {
					Breaker.Result r = breaker.tick(level);
					if (r == Breaker.Result.WORKING) return Status.RUNNING;
					if (r == Breaker.Result.CANT) {
						// out of her reach (the top of a tree): it goes anyway, and is counted
						OpenNpc.LOG.info("[Open NPC] cleared {} from where she stood: {}", breaker.target, breaker.why);
						level.destroyBlock(breaker.target, false, c);
						far++;
					}
					breaker.clear(level);
					breaker = null;
					lastProgress = ticks;
					return Status.RUNNING;
				}
				if (clear.isEmpty()) { phase = Phase.BUILD; return Status.RUNNING; }
				Vec3 me = c.position();
				// (from the top down, so nothing falls into what she has cleared; on each level the nearest first)
				BlockPos next = clear.stream().min(Comparator.<BlockPos>comparingInt(p -> -p.getY()).thenComparingDouble(p -> Vec3.atCenterOf(p).distanceToSqr(me))).orElseThrow();
				clear.remove(next);
				BlockState s = level.getBlockState(next);
				if (!s.isAir() && !s.canBeReplaced()) { emptyFreeHand(); breaker = new Breaker(c, next); }
			}
			case BUILD -> { return build(level); }
			case CHECK -> {
				// a last look over the whole building: anything that came off or was left out goes in again
				List<Cell> again = new ArrayList<>();
				for (Cell t : all) if (!same(level.getBlockState(t.pos), t.state)) again.add(t);
				if (!again.isEmpty() && checks < 2) {
					checks++;
					placed = total - again.size();   // (the ones left out were never counted: only what is really there is)
					for (Cell t : again) { t.waitUntil = 0; t.tries = 0; }
					todo.addAll(again);
					phase = Phase.BUILD;
					return Status.RUNNING;
				}
				shortBy = again.size();
				placed = total - shortBy;
				phase = Phase.FINISH;
			}
			case FINISH -> {
				tidy(level);
				finished();
				ServerPlayer o = c.owner();
				int mins = Math.max(1, Math.round(ticks / 1200.0F));
				String where = o == null || origin == null ? "" : ", " + Math.round(Math.sqrt(center().distSqr(o.blockPosition()))) + " blocks from " + o.getGameProfile().name();
				OpenNpc.LOG.info("[Open NPC] built {}: {} of {} blocks in {} ticks, {} from farther than her reach", plan.name, placed, total, ticks, far);
				return done("built " + plan.title + where + ": " + placed + " blocks in about " + mins + (mins == 1 ? " minute" : " minutes") + (shortBy > 0 ? " (" + shortBy + " blocks short)" : ""));
			}
		}
		return Status.RUNNING;
	}

	private Status giveUp(ServerLevel level, String reason) {
		tidy(level);
		keep(level);
		return fail(reason);
	}

	/** This building goes on (or stays on) her list of unfinished ones, with how far along it is: the newest first. */
	private void keep(ServerLevel level) {
		if (origin == null) return;
		List<Spot> l = SITES.computeIfAbsent(c.getUUID(), k -> new ArrayList<>());
		if (spot == null || !l.contains(spot)) {
			String w = world(level);
			l.removeIf(s -> s.plan.equals(plan.name) && s.world.equals(w) && s.x == origin.getX() && s.y == origin.getY() && s.z == origin.getZ());
			boolean same = turn == Rotation.NONE || turn == Rotation.CLOCKWISE_180;
			spot = new Spot();
			spot.plan = plan.name; spot.title = plan.title; spot.world = w; spot.turn = turn.name();
			spot.x = origin.getX(); spot.y = origin.getY(); spot.z = origin.getZ();
			spot.w = same ? plan.sizeX : plan.sizeZ; spot.d = same ? plan.sizeZ : plan.sizeX;
			l.add(0, spot);
			while (l.size() > KEPT) l.remove(l.size() - 1);
		}
		spot.placed = placed;
		spot.total = total;
		changed(c.getUUID());
	}

	/** Done: it comes off her list of unfinished ones. */
	private void finished() {
		List<Spot> l = SITES.get(c.getUUID());
		if (l != null && spot != null && l.remove(spot)) changed(c.getUUID());
		spot = null;
	}

	private BlockPos center() {
		boolean same = turn == Rotation.NONE || turn == Rotation.CLOCKWISE_180;
		return origin.offset((same ? plan.sizeX : plan.sizeZ) / 2, 0, (same ? plan.sizeZ : plan.sizeX) / 2);
	}

	private Status build(ServerLevel level) {
		if (ticks - toldAt >= 400 && stageNow >= 0 && stageNow < plan.stages.size()) tell("task_status", progress(), plan.stages.get(stageNow));
		if (now == null) {
			if (todo.isEmpty()) {
				if (!pillar.isEmpty()) { comeDown(level); return Status.RUNNING; }
				phase = Phase.CHECK;
				return Status.RUNNING;
			}
			now = pick(level);
			if (now == null) return Status.RUNNING;
			how = How.NEAR;
			stand = null;
			walking = 0; aim = 0; attempts = 0; rising = 0;
			farGo = false;
			nearWhy = "near: not looked for";
			pillarWhy = "pillar: not looked for";
		}
		Cell t = now;
		if (same(level.getBlockState(t.pos), t.state)) { finished(t); return Status.RUNNING; }
		AABB spot = new AABB(t.pos);
		ServerPlayer o = c.owner();
		if (o != null && o.level() == level && o.getBoundingBox().intersects(spot)) {
			// (he is standing where it goes: something else first; his standing there is not her being stuck)
			t.waitUntil = ticks + 40;
			lastProgress = ticks;
			now = null;
			return Status.RUNNING;
		}
		if (!level.getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class, spot, e -> e != c && e != o && e.isAlive() && !e.isSpectator()).isEmpty()) {
			// (a pet or another animal stands where it goes: never a block inside it)
			later(t);
			return Status.RUNNING;
		}
		if (rising > 0) { rise(level); return Status.RUNNING; }
		boolean inTheWay = c.getBoundingBox().intersects(spot) || onPillar(t.pos);
		boolean reach = !inTheWay && reachFrom(level, c.position(), t.pos, Breaker.REACH);
		if (reach || (farGo && !inTheWay)) return place(level, t, !reach);
		aim = 0;
		if (!pillar.isEmpty()) {
			// up on her pillar and it is out of reach: she comes down first. One she went up for gets another spot, and after
			// two that didn't work it goes in from where she stands.
			if (roseFor == t) {
				roseFor = null;
				if (stand != null) bad.add(BlockPos.containing(stand));
				stand = null;
				if (++attempts >= 2) { how = How.FAR; attempts = 0; }
			}
			comeDown(level);
			return Status.RUNNING;
		}
		if (stand == null) {
			// (in the air, coming off a pillar or a step: she looks for her next spot once her feet are down)
			if (!c.onGround() && ++inAir < 40) return Status.RUNNING;
			inAir = 0;
			if (how == How.NEAR) {
				stand = standSpot(level, t.pos);
				if (stand == null) how = How.PILLAR;
			}
			if (how == How.PILLAR) {
				Rise r = scaffold() == null ? null : pillarSpot(level, t.pos);
				if (r == null) how = How.FAR;
				else { stand = r.at(); riseBy = r.by(); }
			}
			if (how == How.FAR) {
				if (inTheWay) {
					stand = aside(level, t.pos);
					if (stand == null) { later(t); return Status.RUNNING; }
				} else if (c.position().distanceTo(Vec3.atCenterOf(t.pos)) <= 10 || walking > 0) {
					farGo = true;
					return Status.RUNNING;
				} else stand = Vec3.atBottomCenterOf(t.pos);
			}
			walking = 0;
			c.freshStart();
		}
		walking++;
		c.walkTo(stand, 1.0);
		if (c.horizontal(stand) < 0.6 && Math.abs(c.getY() - stand.y) < 1.1) {
			c.stopWalking();
			if (how == How.PILLAR) {
				c.setPos(stand.x, c.getY(), stand.z);
				rising = riseBy;
				riseWait = 4;
				roseFor = t;
			} else if (how == How.FAR) {
				if (!inTheWay) farGo = true;
				else if (++attempts > 3) later(t);
				else { bad.add(BlockPos.containing(stand)); stand = null; }
			} else {
				// (she is where she meant to stand and still can't reach it: another spot, then another way)
				bad.add(BlockPos.containing(stand));
				stand = null;
				if (++attempts >= 2) { how = How.PILLAR; attempts = 0; }
			}
			return Status.RUNNING;
		}
		if (walking > 300 || c.stuckFor() > 100) {
			bad.add(BlockPos.containing(stand));
			stand = null;
			if (how == How.FAR) { if (inTheWay) later(t); else farGo = true; }
			else if (++attempts >= 2) { how = how == How.NEAR ? How.PILLAR : How.FAR; attempts = 0; }
		}
		return Status.RUNNING;
	}

	/** She can still walk away from this spot once the block at target is in (one step, by the rules of her walking map). */
	private static boolean wayOut(ServerLevel level, BlockPos a, BlockPos target) {
		boolean up = clearAt(level, a.above(2));
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			BlockPos n = a.relative(dir);
			if (n.equals(target)) continue;
			if (!n.above().equals(target) && roomAt(level, n)) return true;
			if (up && !n.above().equals(target) && !n.above(2).equals(target) && roomAt(level, n.above())) return true;
			if (!n.above().equals(target) && clearAt(level, n) && clearAt(level, n.above())) {
				for (int k = 1; k <= 3; k++) {
					BlockPos q = n.below(k);
					if (q.equals(target) || !clearAt(level, q)) break;
					if (floorAt(level, q.below())) return true;
				}
			}
		}
		return false;
	}

	/** Where her feet go to stand on this block, or null: a spot next to a berry bush or a cactus is fine to stand on (she doesn't touch it). */
	private @Nullable Vec3 standAt(ServerLevel level, BlockPos p) {
		net.minecraft.world.level.pathfinder.PathType t = net.minecraft.world.level.pathfinder.WalkNodeEvaluator.getPathTypeStatic(c, p);
		if (t != net.minecraft.world.level.pathfinder.PathType.WALKABLE && t != net.minecraft.world.level.pathfinder.PathType.DAMAGING_IN_NEIGHBOR) return null;
		Vec3 at = Vec3.atBottomCenterOf(p);
		return level.noCollision(c, c.getBoundingBox().move(at.subtract(c.position()))) ? at : null;
	}

	/** Not now: she looks at this one again in a few seconds, and leaves it out after too many tries. */
	private void later(Cell t) {
		t.waitUntil = ticks + 60;
		if (++t.tries > 6) {
			OpenNpc.LOG.info("[Open NPC] left out {} at {}: no way to put it in", t.state, t.pos);
			todo.remove(t);
		}
		now = null;
	}

	/** The next block: the part she is on, its lowest layer with something that can go in, and there the nearest (one she can reach from where she stands first). */
	private @Nullable Cell pick(ServerLevel level) {
		int stage = Integer.MAX_VALUE;
		for (Cell t : todo) stage = Math.min(stage, t.stage);
		if (stage != stageNow) {
			if (checks == 0 && stageNow >= 0 && stage >= 0 && stage < plan.stages.size()) {
				tell("task_progress", "finished " + plan.stages.get(stageNow) + ", now " + plan.stages.get(stage) + " (" + placed + " of " + total + " blocks placed)", plan.stages.get(stage));
			}
			stageNow = stage;
			bad.clear();
		}
		List<Cell> ready = new ArrayList<>();
		int layer = Integer.MAX_VALUE;
		boolean waiting = false;
		for (Cell t : todo) {
			if (t.stage != stage) continue;
			if (t.waitUntil > ticks) { waiting = true; continue; }
			if (!t.state.canSurvive(level, t.pos)) continue;
			if (t.pos.getY() < layer) { layer = t.pos.getY(); ready.clear(); }
			if (t.pos.getY() == layer) ready.add(t);
		}
		if (ready.isEmpty()) {
			if (waiting) return null;
			// nothing of this part can go in yet (what holds it up comes later): it moves to the next part, or is left out
			for (Iterator<Cell> it = todo.iterator(); it.hasNext();) {
				Cell t = it.next();
				if (t.stage != stage) continue;
				if (stage < plan.stages.size() - 1 && checks == 0) t.stage++;
				else { OpenNpc.LOG.info("[Open NPC] left out {} at {}: nothing to hold it up", t.state, t.pos); it.remove(); }
			}
			return null;
		}
		Vec3 me = c.position();
		ready.sort(Comparator.comparingDouble(t -> Vec3.atCenterOf(t.pos).distanceToSqr(me)));
		for (int i = 0; i < Math.min(ready.size(), 14); i++) {
			Cell t = ready.get(i);
			if (!c.getBoundingBox().intersects(new AABB(t.pos)) && !onPillar(t.pos) && reachFrom(level, me, t.pos, Breaker.REACH)) return t;
		}
		return ready.get(0);
	}

	/** How far along she is, for whoever listens: at the end of each part, and every 20 seconds in between ("task_status"). */
	private void tell(String event, String progress, String part) {
		Map<String, String> d = new LinkedHashMap<>();
		d.put("task", label());
		d.put("progress", progress);
		d.put("part", part);
		d.put("done", String.valueOf(placed));
		d.put("total", String.valueOf(total));
		c.emit(event, d, false);
		toldAt = ticks;
	}

	private boolean onPillar(BlockPos pos) {
		for (Prop p : pillar) if (p.pos().equals(pos)) return true;
		return false;
	}

	private void finished(Cell t) {
		todo.remove(t);
		if (!t.extra) placed++;
		if (now == t) now = null;
		lastProgress = ticks;
	}

	// ---------------------------------------------------------------- putting one block in

	private Status place(ServerLevel level, Cell t, boolean fromFar) {
		c.stopWalking();
		Vec3 at = Vec3.atCenterOf(t.pos);
		c.getLookControl().setLookAt(at.x, at.y, at.z, 30.0F, 40.0F);
		if (aim == 0) show(t.state);   // (the block in her hand, so it looks like what she is placing)
		if (++aim < AIM) return Status.RUNNING;
		if (!t.state.canSurvive(level, t.pos)) { later(t); return Status.RUNNING; }
		BlockState state = t.state;
		if (!free()) {
			if (t.extra) {
				// (never with a block the plan still needs: planks under the floor would be missing from the walls)
				Set<Item> needed = new HashSet<>();
				for (Cell x : todo) if (!x.extra) needed.addAll(itemsFor(x.state));
				List<ItemStack> got = c.take(s -> BuildHouse.FILL.test(s) && !s.is(net.minecraft.tags.ItemTags.PLANKS) && !needed.contains(s.getItem()), 1);
				if (got.isEmpty()) { todo.remove(t); now = null; return Status.RUNNING; }   // (nothing to fill it with: the floor goes over it anyway)
				state = Block.byItem(got.get(0).getItem()).defaultBlockState();
			} else if (!take(t.state)) {
				return giveUp(level, "ran out of blocks with " + placed + " of " + total + " placed: still needs " + missingText(missing()));
			}
		}
		set(level, t.pos, state);
		if (fromFar) {
			far++;
			OpenNpc.LOG.info("[Open NPC] put {} at {} (plan {}) from farther than her reach: she is at {}, {} blocks off; {}; {}", state.getBlock().getName().getString(), t.pos.toShortString(), t.at == null ? "-" : t.at.toShortString(),
				BlockPos.containing(c.position()).subtract(origin).toShortString() + (c.onGround() ? "" : " in the air"), String.format("%.1f", c.getEyePosition().distanceTo(at)), nearWhy, pillarWhy);
		}
		finished(t);
		// (the top of a door or a tall plant goes in with its bottom)
		if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER) {
			for (Cell up : todo) {
				if (!up.pos.equals(t.pos.above()) || up.state.getBlock() != state.getBlock()) continue;
				set(level, up.pos, up.state);
				finished(up);
				break;
			}
		}
		aim = 0;
		return Status.RUNNING;
	}

	private void set(ServerLevel level, BlockPos pos, BlockState want) {
		BlockState there = level.getBlockState(pos);
		if (!there.isAir() && !there.canBeReplaced()) level.destroyBlock(pos, !free(), c);
		// (fences, panes and stairs take their shape from what is next to them, the way they do in a player's hand)
		BlockState s = Block.updateFromNeighbourShapes(want, level, pos);
		if (s.getBlock() != want.getBlock()) s = want;
		level.setBlock(pos, s, Block.UPDATE_ALL);
		walk = null;
		SoundType sound = s.getSoundType();
		level.playSound(null, pos, sound.getPlaceSound(), SoundSource.BLOCKS, (sound.getVolume() + 1.0F) / 2.0F, sound.getPitch() * 0.8F);
		c.swingArm();
	}

	/** From her eyes at `feet`, the spot is within reach and she can see into it: its middle, or the middle of one of its sides. */
	private boolean reachFrom(ServerLevel level, Vec3 feet, BlockPos target, double reach) {
		Vec3 eye = feet.add(0, c.getEyeHeight(), 0);
		Vec3 at = Vec3.atCenterOf(target);
		if (eye.distanceTo(at) > reach) return false;
		if (sees(level, eye, at, target)) return true;
		for (Direction d : Direction.values()) {
			if (sees(level, eye, at.add(d.getStepX() * 0.45, d.getStepY() * 0.45, d.getStepZ() * 0.45), target)) return true;
		}
		return false;
	}

	private boolean sees(ServerLevel level, Vec3 eye, Vec3 point, BlockPos target) {
		BlockHitResult hit = level.clip(new ClipContext(eye, point, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, c));
		return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(target);
	}

	// ---------------------------------------------------------------- where she can walk

	private static boolean clearAt(ServerLevel level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return s.getBlock() instanceof DoorBlock || s.getCollisionShape(level, p).isEmpty();
	}

	private static boolean floorAt(ServerLevel level, BlockPos p) {
		net.minecraft.world.phys.shapes.VoxelShape v = level.getBlockState(p).getCollisionShape(level, p);
		return !v.isEmpty() && v.max(Direction.Axis.Y) <= 1.0;
	}

	private static boolean roomAt(ServerLevel level, BlockPos p) {
		if (lowAt(level, p)) return clearAt(level, p.above()) && clearAt(level, p.above(2));   // (she steps up onto it)
		return clearAt(level, p) && clearAt(level, p.above()) && floorAt(level, p.below());
	}

	/** A block low enough to step onto (a flower pot, a bottom slab, a carpet, a shut trapdoor): she walks over it, never around it. */
	private static boolean lowAt(ServerLevel level, BlockPos p) {
		net.minecraft.world.phys.shapes.VoxelShape v = level.getBlockState(p).getCollisionShape(level, p);
		return !v.isEmpty() && v.max(Direction.Axis.Y) <= 0.5;
	}

	/**
	 * A rough map of every spot she can walk to from where she stands, in and around the building: a block up at a time, down
	 * at most three. It only sorts the spots she looks at (the ones on the map first); the game's own path finder has the last word.
	 */
	private Set<BlockPos> walkable(ServerLevel level) {
		if (walk != null && ticks - walkAt < 10) return walk;
		boolean same = turn == Rotation.NONE || turn == Rotation.CLOCKWISE_180;
		int w = same ? plan.sizeX : plan.sizeZ, d = same ? plan.sizeZ : plan.sizeX;
		int x0 = origin.getX() - 10, x1 = origin.getX() + w + 9, z0 = origin.getZ() - 10, z1 = origin.getZ() + d + 9;
		int y0 = origin.getY() - 6, y1 = origin.getY() + plan.sizeY + 10;
		Set<BlockPos> seen = new HashSet<>();
		ArrayDeque<BlockPos> open = new ArrayDeque<>();
		BlockPos start = BlockPos.containing(c.getX(), c.getY() + 0.5, c.getZ());
		seen.add(start);
		open.add(start);
		while (!open.isEmpty() && seen.size() < 8000) {
			BlockPos a = open.poll();
			boolean up = clearAt(level, a.above(2));
			for (Direction dir : Direction.Plane.HORIZONTAL) {
				BlockPos n = a.relative(dir);
				if (n.getX() < x0 || n.getX() > x1 || n.getZ() < z0 || n.getZ() > z1 || n.getY() < y0 || n.getY() > y1) continue;
				BlockPos to = null;
				if (roomAt(level, n)) to = n;
				else if (up && roomAt(level, n.above())) to = n.above();
				else if (clearAt(level, n) && clearAt(level, n.above())) {
					for (int k = 1; k <= 3; k++) {
						BlockPos q = n.below(k);
						if (!clearAt(level, q)) break;
						if (floorAt(level, q.below())) { to = q; break; }
					}
				}
				if (to != null && seen.add(to)) open.add(to);
			}
		}
		walk = seen;
		walkAt = ticks;
		return seen;
	}

	/** The nearest spot within reach that she can walk to. */
	private @Nullable Vec3 standSpot(ServerLevel level, BlockPos target) {
		List<Vec3> spots = new ArrayList<>();
		AABB spot = new AABB(target);
		Vec3 me = c.position();
		int standable = 0;
		for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) for (int dy = -5; dy <= 2; dy++) {
			BlockPos p = target.offset(dx, dy, dz);
			if (bad.contains(p)) continue;
			Vec3 at = standAt(level, p);
			if (at == null) continue;
			standable++;
			if (c.getBoundingBox().move(at.subtract(me)).intersects(spot)) continue;
			if (!reachFrom(level, at, target, Breaker.REACH - 0.6)) continue;
			if (!wayOut(level, p, target)) continue;   // (never a nook the new block shuts: she would be boxed in)
			spots.add(at);
		}
		Set<BlockPos> map = walkable(level);
		spots.sort(Comparator.comparingDouble(a -> (map.contains(BlockPos.containing(a)) ? 0 : 1000) + a.distanceToSqr(me) + Math.abs(a.y - me.y) * 3));
		int tried = 0, onMap = 0;
		for (Vec3 at : spots) {
			if (at.distanceToSqr(me) < 0.3) return at;
			boolean known = map.contains(BlockPos.containing(at));
			if (known) onMap++;
			// (the first few she can walk to by her own map. Not one off it: the game's path finder can send her the long way round into
			// a nook she can't get out of, and then every block left goes in from where she is stuck)
			if (!known || ++tried > 6) break;
			net.minecraft.world.level.pathfinder.Path path = c.getNavigation().createPath(BlockPos.containing(at), 0);
			if (path != null && path.canReach()) return at;
		}
		nearWhy = "near: " + standable + " places to stand, " + spots.size() + " within reach, " + spots.stream().filter(a -> map.contains(BlockPos.containing(a))).count() + " of them she can walk to (her map: " + map.size() + " spots from " + BlockPos.containing(c.getX(), c.getY() + 0.5, c.getZ()).subtract(origin).toShortString() + ", standing on " + level.getBlockState(c.blockPosition().below()).getBlock().getName().getString() + "/" + level.getBlockState(c.blockPosition()).getBlock().getName().getString() + ")";
		return null;
	}

	/** A spot to step to when she stands where the block goes. */
	private @Nullable Vec3 aside(ServerLevel level, BlockPos target) {
		AABB spot = new AABB(target);
		Vec3 me = c.position();
		Vec3 best = null;
		for (int dx = -3; dx <= 3; dx++) for (int dz = -3; dz <= 3; dz++) for (int dy = -2; dy <= 2; dy++) {
			BlockPos p = target.offset(dx, dy, dz);
			if (bad.contains(p)) continue;
			Vec3 at = c.standableAt(level, p);   // (stepping aside: only open ground, never a nook by a bush)
			if (at == null || c.getBoundingBox().move(at.subtract(me)).intersects(spot)) continue;
			if (best == null || at.distanceToSqr(me) < best.distanceToSqr(me)) best = at;
		}
		return best;
	}

	// ---------------------------------------------------------------- the pillar

	private static boolean open(ServerLevel level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return s.isAir() || (s.canBeReplaced() && level.getFluidState(p).isEmpty());
	}

	/** What she builds her pillar with: dirt when blocks are free, else a block of dirt or stone from her bag (null: none). */
	private @Nullable Item scaffold() {
		if (free()) return Items.DIRT;
		for (ItemStack s : c.bagStacks()) if ((s.is(Items.DIRT) || s.is(Items.COBBLESTONE) || s.is(Items.COBBLED_DEEPSLATE)) && s.getCount() > 0) return s.getItem();
		return null;
	}

	/** A spot she can walk to and go up from, a block at a time, until the spot is within reach: the least blocks up, then the nearest. */
	private @Nullable Rise pillarSpot(ServerLevel level, BlockPos target) {
		List<Rise> found = new ArrayList<>();
		Map<Rise, Double> score = new HashMap<>();
		AABB spot = new AABB(target);
		Vec3 me = c.position();
		Set<BlockPos> map = walkable(level);
		for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) {
			if (dx * dx + dz * dz > 18) continue;
			for (int dy = -11; dy <= 0; dy++) {
				BlockPos p = target.offset(dx, dy, dz);
				if (bad.contains(p)) continue;
				Vec3 at = c.standableAt(level, p);
				if (at == null) continue;
				for (int k = 1; k <= 10; k++) {
					BlockPos add = p.above(k - 1), top = p.above(k);
					if (add.equals(target) || !open(level, add)) break;
					if (!level.getBlockState(top).getCollisionShape(level, top).isEmpty() || !level.getBlockState(top.above()).getCollisionShape(level, top.above()).isEmpty()) break;
					Vec3 feet = Vec3.atBottomCenterOf(top);
					if (c.getBoundingBox().move(feet.subtract(me)).intersects(spot)) continue;
					if (!reachFrom(level, feet, target, Breaker.REACH - 0.4)) continue;
					Rise r = new Rise(at, k);
					found.add(r);
					score.put(r, (map.contains(p) ? 0 : 1000) + k * 3 + at.distanceTo(me) * 0.5);
					break;
				}
			}
		}
		found.sort(Comparator.comparingDouble(score::get));
		int tried = 0, onMap = 0;
		for (Rise r : found) {
			if (r.at().distanceToSqr(me) < 0.3) return r;
			boolean known = score.get(r) < 1000;
			if (known) onMap++;
			if (++tried > (known ? 6 : onMap + 2)) break;
			net.minecraft.world.level.pathfinder.Path path = c.getNavigation().createPath(BlockPos.containing(r.at()), 0);
			if (path != null && path.canReach()) return r;
		}
		pillarWhy = "pillar: " + found.size() + " places to go up from, " + found.stream().filter(r -> score.get(r) < 1000).count() + " of them she can walk to";
		return null;
	}

	/** One block up: a block under her feet, and she is on top of it. */
	private void rise(ServerLevel level) {
		c.stopWalking();
		if (--riseWait > 0) return;
		BlockPos feet = BlockPos.containing(c.getX(), c.getY() + 0.5, c.getZ());
		Item item = scaffold();
		BlockPos head = feet.above(2);
		if (item == null || !open(level, feet) || !level.getBlockState(head).getCollisionShape(level, head).isEmpty()) { rising = 0; return; }
		Block block = Block.byItem(item);
		if (!free()) c.take(s -> s.is(item), 1);
		showItem(item);
		level.setBlock(feet, block.defaultBlockState(), Block.UPDATE_ALL);
		SoundType sound = block.defaultBlockState().getSoundType();
		level.playSound(null, feet, sound.getPlaceSound(), SoundSource.BLOCKS, (sound.getVolume() + 1.0F) / 2.0F, sound.getPitch() * 0.8F);
		c.swingArm();
		c.setPos(feet.getX() + 0.5, feet.getY() + 1.0, feet.getZ() + 0.5);
		c.setDeltaMovement(Vec3.ZERO);
		c.resetFallDistance();
		pillar.addLast(new Prop(feet, block, free() ? null : item));
		walk = null;
		rising--;
		riseWait = 6;
		lastProgress = ticks;
	}

	/** One block down: the top of her pillar goes, and she drops onto the next. */
	private void comeDown(ServerLevel level) {
		c.stopWalking();
		if (--downWait > 0) return;
		if (!c.onGround() && ++falling < 30) return;
		falling = 0;
		Prop top = pillar.removeLast();
		if (level.getBlockState(top.pos()).is(top.block())) {
			level.destroyBlock(top.pos(), false, c);
			c.swingArm();
			if (top.item() != null) c.addToBag(new ItemStack(top.item()));
		}
		downWait = 5;
		walk = null;
		lastProgress = ticks;
	}

	// ---------------------------------------------------------------- her blocks

	/** What a block of the plan costs her (nothing for the top half of a door: it comes with the bottom). */
	static List<Item> itemsFor(BlockState s) {
		Block b = s.getBlock();
		if (s.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) return List.of();
		if (s.hasProperty(BlockStateProperties.BED_PART) && s.getValue(BlockStateProperties.BED_PART) == net.minecraft.world.level.block.state.properties.BedPart.HEAD) return List.of();   // (a bed's head comes with its foot)
		if (b instanceof FlowerPotBlock pot) {
			Item plant = pot.getPotted().asItem();
			return plant == Items.AIR ? List.of(Items.FLOWER_POT) : List.of(Items.FLOWER_POT, plant);
		}
		Item it = b.asItem();
		if (it == Items.AIR) {
			// (the stem of a hanging plant is placed with the same item as its tip)
			String id = BuiltInRegistries.BLOCK.getKey(b).getPath();
			if (id.endsWith("_plant")) it = BuiltInRegistries.BLOCK.getOptional(Identifier.withDefaultNamespace(id.substring(0, id.length() - 6))).map(Block::asItem).orElse(Items.AIR);
		}
		return it == Items.AIR ? List.of() : List.of(it);
	}

	private boolean take(BlockState s) {
		List<Item> items = itemsFor(s);
		for (Item it : items) if (c.countItem(it) < 1) return false;
		for (Item it : items) c.take(st -> st.is(it), 1);
		return true;
	}

	/** What she still needs and doesn't carry. */
	private Map<Item, Integer> missing() {
		Map<Item, Integer> need = new LinkedHashMap<>();
		for (Cell t : todo) if (!t.extra) for (Item it : itemsFor(t.state)) need.merge(it, 1, Integer::sum);
		Map<Item, Integer> out = new LinkedHashMap<>();
		need.forEach((it, n) -> { int lack = n - c.countItem(it); if (lack > 0) out.put(it, lack); });
		return out;
	}

	static String missingText(Map<Item, Integer> missing) {
		List<Map.Entry<Item, Integer>> l = new ArrayList<>(missing.entrySet());
		l.sort((a, b) -> b.getValue() - a.getValue());
		List<String> parts = new ArrayList<>();
		for (int i = 0; i < Math.min(5, l.size()); i++) parts.add(l.get(i).getValue() + " " + Crafter.name(l.get(i).getKey()));
		return String.join(", ", parts) + (l.size() > 5 ? " and " + (l.size() - 5) + " other kinds of block" : "");
	}

	private void show(BlockState state) {
		List<Item> items = itemsFor(state);
		if (!items.isEmpty()) showItem(items.get(items.size() - 1));
	}

	/** Takes the block in hand. A free one is only there to be seen: what she was holding goes in her bag first. */
	private void showItem(Item item) {
		if (free()) {
			if (!handSaved) {
				handSaved = true;
				ItemStack was = c.getMainHandItem();
				if (!was.isEmpty()) { c.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY); c.addToBag(was); }
			}
			if (!c.getMainHandItem().is(item)) c.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(item));
			freeInHand = true;
		} else c.holdMatching(s -> s.is(item));
	}

	/** A free block never ends up in her bag. */
	private void emptyFreeHand() {
		if (!freeInHand) return;
		c.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
		freeInHand = false;
	}

	/** The same block the same way round (how it joins its neighbours doesn't count, and neither does a door, trapdoor or gate standing open). */
	public static boolean same(BlockState have, BlockState want) {
		if (have.getBlock() != want.getBlock()) return false;
		for (Property<?> p : want.getProperties()) {
			if (!KEEP.contains(p.getName())) continue;
			if (p.getName().equals("open")) continue;   // (doors, trapdoors and gates get opened and shut by hand)
			if (!have.hasProperty(p) || !have.getValue(p).equals(want.getValue(p))) return false;
		}
		return true;
	}

	// ---------------------------------------------------------------- where

	private static Rotation turnFor(Direction front) {
		for (Rotation r : Rotation.values()) if (r.rotate(Direction.SOUTH) == front) return r;
		return Rotation.NONE;
	}

	/**
	 * Looking over the land where the owner is looking, the front of the building facing him: never to his sides or behind him,
	 * so he is the one who picks the place. All she picks is how far ahead it starts, a few blocks nearer or farther on his line
	 * of sight: near him, unless farther off is a good deal less work. She reads the ground of every spot she could take there (a
	 * piece of land at a time, the land loaded as it comes, so a big building's spot is found without the game stopping). Ground
	 * that isn't level is no reason to pass a spot by: one level floor, with the bumps dug away and the dips under it filled in,
	 * counted as work. It won't do with water on more than a little of it, something built on it, him standing on it, or far more
	 * digging and filling than the building itself; when none will do, she says what is in the way, and he looks somewhere else.
	 */
	private final class Survey {
		private final @Nullable ServerPlayer o;
		private final Ahead ahead;
		// every spot she could take, the nearest first, and the land they all lie on
		private final int w, d, ax, az, sx, sz;
		private final List<int[]> spots = new ArrayList<>();   // (x0, z0, gap)
		private final int[] ground, trees;
		private final byte[] kind;                          // (1: natural ground, 2: water over it)
		private final Map<Integer, String> odd = new HashMap<>();   // (what is there where it isn't natural ground: "Cobblestone")
		private final List<Long> toRead = new ArrayList<>();
		private final Set<Long> asked = new HashSet<>();
		private int readDone = 0;
		private final int since = ticks;
		// what was found
		@Nullable BlockPos origin;
		Rotation turn = Rotation.NONE;
		private int wet = 0, built = 0, onHim = 0, tooMuch = 0, leastWork = Integer.MAX_VALUE;
		private @Nullable String inTheWay;

		Survey(ServerLevel level) {
			o = c.owner();
			ahead = Ahead.of(c, level);
			turn = turnFor(ahead.front());
			boolean same = turn == Rotation.NONE || turn == Rotation.CLOCKWISE_180;
			w = same ? plan.sizeX : plan.sizeZ;
			d = same ? plan.sizeZ : plan.sizeX;
			int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
			for (int gap = Ahead.NEAREST; gap <= Ahead.FARTHEST; gap++) {
				Vec3 middle = ahead.at(gap, plan.sizeZ / 2.0);
				int x0 = (int) Math.round(middle.x - w / 2.0), z0 = (int) Math.round(middle.z - d / 2.0);
				spots.add(new int[] {x0, z0, gap});
				minX = Math.min(minX, x0); minZ = Math.min(minZ, z0);
				maxX = Math.max(maxX, x0 + w - 1); maxZ = Math.max(maxZ, z0 + d - 1);
			}
			ax = minX; az = minZ; sx = maxX - minX + 1; sz = maxZ - minZ + 1;
			ground = new int[sx * sz];
			trees = new int[sx * sz];
			kind = new byte[sx * sz];
			for (int cx = ax >> 4; cx <= maxX >> 4; cx++) for (int cz = az >> 4; cz <= maxZ >> 4; cz++) toRead.add(key(cx, cz));
		}

		int chunks() { return toRead.size(); }
		int read() { return readDone; }

		/** On with the looking: null while there is more to read, then whether a spot was found. */
		@Nullable Boolean step(ServerLevel level) {
			long t0 = System.nanoTime();
			// the land: what is loaded is read now (a little at a time), the rest is asked for and read as it comes
			for (int i = 0; i < toRead.size() && System.nanoTime() - t0 < 25_000_000L; i++) {
				long k = toRead.get(i);
				if (k == Long.MIN_VALUE) continue;
				int cx = (int) (k >> 32), cz = (int) k;
				if (!Land.ready(level, cx, cz)) {
					if (!Land.works() || ticks - since > 20 * 60) Land.now(level, cx, cz);   // (asking doesn't work, or it is taking too long: now)
					else { if (asked.size() < 256 && asked.add(k)) Land.ask(level, cx, cz); continue; }
				}
				readChunk(level, cx, cz);
				if (asked.remove(k)) Land.release(level, cx, cz);
				toRead.set(i, Long.MIN_VALUE);
				readDone++;
			}
			if (readDone < toRead.size()) return null;
			letGo(level);
			return pick();
		}

		/** The ground of one piece of land's columns that lie where she looks. */
		private void readChunk(ServerLevel level, int cx, int cz) {
			BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
			for (int x = Math.max(ax, cx << 4); x <= Math.min(ax + sx - 1, (cx << 4) + 15); x++)
				for (int z = Math.max(az, cz << 4); z <= Math.min(az + sz - 1, (cz << 4) + 15); z++) {
					int i = (x - ax) * sz + (z - az);
					int y = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1, n = 0;
					byte k = 0;
					while (y > level.getMinY()) {
						BlockState st = level.getBlockState(p.set(x, y, z));
						if (st.is(BlockTags.LOGS) || st.is(BlockTags.LEAVES)) { n++; if (!st.getFluidState().isEmpty()) k |= 2; y--; continue; }
						if (st.isAir() || st.getCollisionShape(level, p).isEmpty()) { if (!st.getFluidState().isEmpty()) k |= 2; y--; continue; }
						break;
					}
					BlockState top = level.getBlockState(p.set(x, y, z));
					if (BuildHouse.naturalGround(top)) k |= 1;
					else odd.put(i, top.getBlock().getName().getString());
					ground[i] = y;
					trees[i] = n;
					kind[i] = k;
				}
		}

		/** Weighs the spots: the nearest that will do, unless one farther on is a good deal less work; false when none will. */
		private boolean pick() {
			double best = Double.MAX_VALUE;
			int[] bestAt = null;
			int bestBase = 0, bestDig = 0, bestFill = 0;
			int lowest = Integer.MAX_VALUE, highest = Integer.MIN_VALUE;
			for (int v : ground) { lowest = Math.min(lowest, v); highest = Math.max(highest, v); }
			int[] count = new int[Math.max(1, highest - lowest + 1)];
			int limitWork = 3 * plan.pieces.size() + 500, n = w * d;
			for (int[] sp : spots) {
				int x0 = sp[0], z0 = sp[1];
				if (o != null && o.getX() > x0 - 1.5 && o.getX() < x0 + w + 1.5 && o.getZ() > z0 - 1.5 && o.getZ() < z0 + d + 1.5) { onHim++; continue; }
				java.util.Arrays.fill(count, 0);
				int water = 0, notGround = 0;
				for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) {
					int i = (x0 - ax + x) * sz + (z0 - az + z);
					count[ground[i] - lowest]++;
					if ((kind[i] & 2) != 0) water++;
					if ((kind[i] & 1) == 0) { notGround++; if (inTheWay == null) inTheWay = odd.get(i); }
				}
				if (notGround > 0) { built++; continue; }
				if (water > n / 50) { wet++; continue; }
				// the floor's level: a third of the ground lower, two thirds higher (she would sooner dig a bump than build up a dip)
				int base = lowest;
				for (int seen = 0, h = 0; h < count.length; h++) { seen += count[h]; if (seen * 3 > n) { base = lowest + h; break; } }
				int dig = 0, fill = 0, wood = 0;
				for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) {
					int i = (x0 - ax + x) * sz + (z0 - az + z), dev = ground[i] - base;
					if (dev > 0) dig += Math.min(dev, plan.sizeY); else fill += Math.min(-dev, 64);
					wood += trees[i];
				}
				int work = dig + fill + wood;
				leastWork = Math.min(leastWork, work);
				if (work > limitWork) { tooMuch++; continue; }
				double cost = dig + fill * 2.0 + wood * 1.5 + water * 10.0 + (sp[2] - Ahead.NEAREST) * 10.0;   // (each block farther off has to save ten blocks' work)
				if (cost < best) { best = cost; bestAt = sp; bestBase = base; bestDig = dig; bestFill = fill; }
			}
			if (bestAt == null) return false;
			origin = new BlockPos(bestAt[0], bestBase + 1, bestAt[1]);
			if (bestDig + bestFill > 0) OpenNpc.LOG.info("[Open NPC] spot for {} at {}: about {} blocks of ground to dig away and {} to fill in", plan.name, origin, bestDig, bestFill);
			return true;
		}

		/** Why it can't go where he is looking, in plain words: what is in the way, and that he can look somewhere else. */
		String why() {
			OpenNpc.LOG.info("[Open NPC] no spot for {} {} of {}: {} places looked at ({} with something built on them{}, {} with water, {} too uneven, {} where the owner stands)",
				plan.name, ahead.dir().getSerializedName(), BlockPos.containing(ahead.from()), spots.size(), built, inTheWay == null ? "" : " (" + inTheWay + ")", wet, tooMuch, onHim);
			int across = plan.sizeX + 2, deep = plan.sizeZ + 2;
			String need = "it needs open ground about " + across + " blocks wide and " + deep + " deep, right where you are looking", look = "; look toward an open spot and ask again";
			if (tooMuch > 0 && tooMuch >= built && tooMuch >= wet) return "it can't go where you are looking: the ground there is too uneven (it would take about " + leastWork + " blocks dug away and filled in, more than three times the building); " + need + look;
			if (wet > 0 && wet >= built) return "it can't go where you are looking: there is water in the way; " + need + look;
			if (built > 0) return "it can't go where you are looking: there is something in the way" + (inTheWay == null ? "" : " (" + inTheWay + ")") + "; " + need + look;
			return "it can't go where you are standing; " + need + look;
		}

		/** The land it asked for and hasn't read goes back to the game. */
		void letGo(ServerLevel level) {
			for (long k : asked) Land.release(level, (int) (k >> 32), (int) k);
			asked.clear();
		}
	}

	/** Every block of the plan at its place in the world, what is already there, what has to go first, and the dips to fill under the floor. */
	private void layout(ServerLevel level) {
		BlockPos a = BlockPos.ZERO.rotate(turn), b = new BlockPos(plan.sizeX - 1, 0, plan.sizeZ - 1).rotate(turn);
		int minX = Math.min(a.getX(), b.getX()), minZ = Math.min(a.getZ(), b.getZ());
		int maxX = Math.max(a.getX(), b.getX()), maxZ = Math.max(a.getZ(), b.getZ());
		Set<BlockPos> mine = new HashSet<>();
		List<Cell> fill = new ArrayList<>();
		for (Plan.Piece piece : plan.pieces) {
			BlockPos q = piece.at().rotate(turn);
			BlockPos pos = origin.offset(q.getX() - minX, q.getY(), q.getZ() - minZ);
			Cell t = new Cell(pos, piece.at(), piece.state().rotate(turn), piece.stage(), false);
			mine.add(pos);
			all.add(t);
			total++;
			if (same(level.getBlockState(pos), t.state)) placed++;
			else todo.add(t);
			if (q.getY() == 0) {
				// (down to firm ground: a dip under the floor is filled in, as deep as it goes, up to 64 blocks)
				for (int down = 1; down <= 64 && pos.getY() - down > level.getMinY(); down++) {
					BlockPos under = pos.below(down);
					if (level.getBlockState(under).isFaceSturdy(level, under, Direction.UP)) break;
					fill.add(new Cell(under, null, Blocks.DIRT.defaultBlockState(), -1, true));
				}
			}
		}
		todo.addAll(fill);
		fills = fill.size();
		// (what is in the way: from the floor's level up to the top of whatever stands on each column; over that there is only air)
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		for (int x = origin.getX(); x <= origin.getX() + maxX - minX; x++)
			for (int z = origin.getZ(); z <= origin.getZ() + maxZ - minZ; z++) {
				int top = Math.min(origin.getY() + plan.sizeY - 1, level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1);
				for (int y = origin.getY(); y <= top; y++) {
					p.set(x, y, z);
					if (mine.contains(p)) continue;
					BlockState s = level.getBlockState(p);
					if (s.isAir() || s.canBeReplaced()) continue;
					// (going on with a house she started: only the ground, plants, trees and what she stood on go; what he put in it stays)
					if (resumed && !(BuildHouse.naturalGround(s) || BuildHouse.plant(s) || s.is(BlockTags.LOGS) || s.is(BlockTags.LEAVES) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.COBBLED_DEEPSLATE))) continue;
					clear.add(p.immutable());
				}
			}
	}

	// ---------------------------------------------------------------- stopping

	/** Nothing of hers is left behind: the pillar goes, she is back on the ground, and the block she was showing is gone. */
	private void tidy(ServerLevel level) {
		if (breaker != null) { breaker.clear(level); breaker = null; }
		if (!pillar.isEmpty()) {
			Prop base = pillar.peekFirst();
			while (!pillar.isEmpty()) {
				Prop p = pillar.removeLast();
				if (!level.getBlockState(p.pos()).is(p.block())) continue;
				level.removeBlock(p.pos(), false);
				if (p.item() != null) c.addToBag(new ItemStack(p.item()));
			}
			c.setPos(base.pos().getX() + 0.5, base.pos().getY(), base.pos().getZ() + 0.5);
			c.setDeltaMovement(Vec3.ZERO);
			c.resetFallDistance();
		}
		emptyFreeHand();
	}

	@Override
	public void cancel(ServerLevel level) {
		tidy(level);
		keep(level);   // (stopped: how far along it is, for carrying on later)
		letLandGo(level);
	}

	// ---------------------------------------------------------------- the land under the building

	/** The pieces of land under the building, one more all round: asked for, to stay loaded while she is on it. */
	private void askLand(ServerLevel level) {
		BlockPos a = BlockPos.ZERO.rotate(turn), b = new BlockPos(plan.sizeX - 1, 0, plan.sizeZ - 1).rotate(turn);
		int w = Math.abs(b.getX() - a.getX()), d = Math.abs(b.getZ() - a.getZ());
		for (int cx = (origin.getX() >> 4) - 1; cx <= ((origin.getX() + w) >> 4) + 1; cx++)
			for (int cz = (origin.getZ() >> 4) - 1; cz <= ((origin.getZ() + d) >> 4) + 1; cz++) {
				long k = key(cx, cz);
				if (held.add(k)) Land.ask(level, cx, cz);
			}
	}

	/** True once all of the land under the building is loaded (after two minutes the rest is loaded at once, the game waiting for it). */
	private boolean landReady(ServerLevel level) {
		boolean late = !Land.works() || ticks - landSince > 20 * 120;
		for (long k : held) {
			int cx = (int) (k >> 32), cz = (int) k;
			if (Land.ready(level, cx, cz)) continue;
			if (!late) return false;
			Land.now(level, cx, cz);
		}
		return true;
	}

	/** A piece of land's number as one long (x high, z low). */
	static long key(int cx, int cz) { return ((long) cx << 32) | (cz & 0xFFFFFFFFL); }

	/** The land she asked for goes back to the game. */
	private void letLandGo(ServerLevel level) {
		if (survey != null) { survey.letGo(level); survey = null; }
		for (long k : held) Land.release(level, (int) (k >> 32), (int) k);
		held.clear();
	}
}
