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
 * Builds a whole building from a plan (see {@link Plan}), block by block, the way a player would: she picks a level, open
 * spot in front of the owner with the front facing him, clears what is in the way, and then goes part by part (the floor,
 * the walls, the next floor, the roof, the finishing touches), each part layer by layer, placing the blocks nearest her first.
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
	private enum Phase { SITE, CLEAR, BUILD, CHECK, FINISH }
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

	/** Where she is building, kept so a build that was stopped picks up where it left off (until the game is closed). */
	private record Site(String plan, ResourceKey<Level> world, BlockPos origin, Rotation turn) {}

	private static final Map<UUID, Site> SITES = new HashMap<>();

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
			case SITE -> "looking for a spot";
			case CLEAR -> "clearing the spot, 0 of " + total + " blocks placed";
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

	@Override
	protected Status step(ServerLevel level) {
		if (ticks > limit) return giveUp(level, "took too long");
		if (ticks - lastProgress > 20 * 60 * 4) return giveUp(level, "got stuck with " + placed + " of " + total + " blocks placed");
		switch (phase) {
			case SITE -> {
				Site old = SITES.get(c.getUUID());
				ServerPlayer o = c.owner();
				Vec3 from = o != null && o.level() == level ? o.position() : c.position();
				if (old != null && old.plan().equals(plan.name) && old.world().equals(level.dimension()) && Vec3.atCenterOf(old.origin()).distanceTo(from) < 64) {
					origin = old.origin();
					turn = old.turn();
					resumed = true;
				} else if (!findSite(level)) {
					int w = Math.max(plan.sizeX, plan.sizeZ) + 2;
					return fail("no level, open spot in front of you for it (it needs about " + w + " by " + w + " blocks of flat ground with nothing built on it)");
				}
				SITES.put(c.getUUID(), new Site(plan.name, level.dimension(), origin, turn));
				layout(level);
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
				BlockPos next = clear.stream().min(Comparator.comparingDouble(p -> Vec3.atCenterOf(p).distanceToSqr(me))).orElseThrow();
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
				SITES.remove(c.getUUID());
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
		return fail(reason);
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

	/** A level, open spot in front of the owner (then to his sides, then behind him), the front of the building facing him. */
	private boolean findSite(ServerLevel level) {
		ServerPlayer o = c.owner();
		boolean here = o != null && o.level() == level;
		Vec3 from = here ? o.position() : c.position();
		Direction look = here ? o.getDirection() : c.getDirection();
		if (look.getAxis() == Direction.Axis.Y) look = Direction.NORTH;
		int[] why = new int[1];
		for (int n = 0; n < 4; n++) {
			Direction dir = n == 0 ? look : n == 1 ? look.getClockWise() : n == 2 ? look.getCounterClockWise() : look.getOpposite();
			Rotation r = turnFor(dir.getOpposite());
			boolean same = r == Rotation.NONE || r == Rotation.CLOCKWISE_180;
			int w = same ? plan.sizeX : plan.sizeZ, d = same ? plan.sizeZ : plan.sizeX;
			int deep = dir.getAxis() == Direction.Axis.Z ? d : w;
			Direction side = dir.getClockWise();
			double best = Double.MAX_VALUE;
			BlockPos bestAt = null;
			for (int gap = 4; gap <= 12; gap += 2) for (int off = -8; off <= 8; off += 2) {
				double cx = from.x + dir.getStepX() * (gap + deep / 2.0) + side.getStepX() * off;
				double cz = from.z + dir.getStepZ() * (gap + deep / 2.0) + side.getStepZ() * off;
				int x0 = (int) Math.round(cx - w / 2.0), z0 = (int) Math.round(cz - d / 2.0);
				int[] base = new int[1];
				double cost = siteCost(level, x0, z0, w, d, here ? o : null, base);
				if (cost < 0) { why[0]++; continue; }
				cost += Math.abs(off) * 0.75 + (gap - 4) * 0.5;
				if (cost < best) { best = cost; bestAt = new BlockPos(x0, base[0] + 1, z0); }
			}
			if (bestAt != null) {
				origin = bestAt;
				turn = r;
				return true;
			}
		}
		OpenNpc.LOG.info("[Open NPC] no spot for {} around {}: {} places looked at, none level and open", plan.name, BlockPos.containing(from), why[0]);
		return false;
	}

	/** How much work a spot is (bumps to dig, dips to fill, trees to clear), or -1 when it won't do. */
	private double siteCost(ServerLevel level, int x0, int z0, int w, int d, @Nullable ServerPlayer o, int[] baseOut) {
		int[][] g = new int[w][d];
		Map<Integer, Integer> seen = new HashMap<>();
		for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) {
			g[x][z] = ground(level, x0 + x, z0 + z);
			seen.merge(g[x][z], 1, Integer::sum);
		}
		int base = 0, most = -1;
		for (Map.Entry<Integer, Integer> e : seen.entrySet()) if (e.getValue() > most) { most = e.getValue(); base = e.getKey(); }
		if (o != null && o.getX() > x0 - 1.5 && o.getX() < x0 + w + 1.5 && o.getZ() > z0 - 1.5 && o.getZ() < z0 + d + 1.5) return -1;
		double cost = 0;
		int trees = 0;
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) {
			int dev = g[x][z] - base;
			if (Math.abs(dev) > 2) return -1;
			if (!BuildHouse.naturalGround(level.getBlockState(p.set(x0 + x, g[x][z], z0 + z)))) return -1;
			cost += Math.abs(dev) * (dev > 0 ? 2 : 1);
			for (int y = Math.min(base, g[x][z]) + 1; y <= base + plan.sizeY; y++) {
				p.set(x0 + x, y, z0 + z);
				if (!level.getFluidState(p).isEmpty()) return -1;
				if (y <= g[x][z]) continue;
				BlockState s = level.getBlockState(p);
				if (s.isAir() || s.getCollisionShape(level, p).isEmpty()) continue;   // (grass, flowers, petals: they go as she builds)
				if (s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS)) { trees++; continue; }
				return -1;   // (something someone built, or rock hanging over the spot)
			}
		}
		if (trees > 120) return -1;
		baseOut[0] = base;
		return cost + trees * 1.5;
	}

	/** The y of the top ground block (not plants, not trees). */
	private static int ground(ServerLevel level, int x, int z) {
		int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos(x, y, z);
		while (y > level.getMinY()) {
			BlockState s = level.getBlockState(p.setY(y));
			if (!(s.isAir() || s.getCollisionShape(level, p).isEmpty() || s.is(BlockTags.LOGS) || s.is(BlockTags.LEAVES))) break;
			y--;
		}
		return y;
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
				for (int down = 1; down <= 2; down++) {
					BlockPos under = pos.below(down);
					if (level.getBlockState(under).isFaceSturdy(level, under, Direction.UP)) break;
					fill.add(new Cell(under, null, Blocks.DIRT.defaultBlockState(), -1, true));
				}
			}
		}
		todo.addAll(fill);
		for (BlockPos p : BlockPos.betweenClosed(origin, origin.offset(maxX - minX, plan.sizeY - 1, maxZ - minZ))) {
			if (mine.contains(p)) continue;
			BlockState s = level.getBlockState(p);
			if (s.isAir() || s.canBeReplaced()) continue;
			// (going on with a house she started: only the ground, plants, trees and what she stood on go; what he put in it stays)
			if (resumed && !(BuildHouse.naturalGround(s) || BuildHouse.plant(s) || s.is(BlockTags.LOGS) || s.is(BlockTags.LEAVES) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.COBBLED_DEEPSLATE))) continue;
			clear.add(p.immutable());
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
	}
}
