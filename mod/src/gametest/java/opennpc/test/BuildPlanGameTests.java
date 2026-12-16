package opennpc.test;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import opennpc.CompanionBody;
import opennpc.OpenNpc;
import opennpc.jobs.BuildPlan;
import opennpc.jobs.Plan;

/**
 * Building from a plan in a real (headless) Minecraft server: she builds the whole cherry house by herself, every block
 * of the plan where it belongs, and nothing but the owner telling her to stop ends the build.
 */
public class BuildPlanGameTests {
	/** Open air over the whole floor, high enough for the house and the pillars she goes up on. */
	static void sky(GameTestHelper h) {
		for (int x = -16; x <= 27; x++) for (int z = -16; z <= 27; z++) for (int y = 10; y <= 24; y++) h.setBlock(x, y, z, Blocks.AIR);
	}

	/** The owner at one side of the floor, looking across it. */
	static void ownerLooksAcross(GameTestHelper h, CompanionGameTests.Scene s) {
		s.ownerAt(-12, 5);
		BlockPos a = h.absolutePos(new BlockPos(-12, 0, 5)), b = h.absolutePos(new BlockPos(0, 0, 5));
		s.ownerFacing(Direction.getApproximateNearest(b.getX() - a.getX(), 0, b.getZ() - a.getZ()).toYRot());
	}

	@GameTest(environment = "opennpc-test:build_plan", maxTicks = 60000)
	public void builds_the_cherry_house_from_its_plan(GameTestHelper h) throws Exception {
		List<String> ev = new ArrayList<>();
		var s = JobGameTests.scene(h, ev);
		sky(h);
		ownerLooksAcross(h, s);
		BuildPlan job = BuildPlan.create(s.ana(), true, "cherry_house", null, "yes");
		List<String> said = new ArrayList<>();
		h.runAfterDelay(2, () -> s.ana().startJob(job));
		h.onEachTick(() -> {
			if (h.getTick() % 1200 == 0 && s.ana().job() != null) { said.add(s.ana().doing()); OpenNpc.LOG.info("[test] plan: t={} {}", h.getTick(), s.ana().doing()); }
		});
		JobGameTests.when(h, s, () -> {
			Map<BlockPos, BlockState> cells = job.cells();
			int wrong = 0;
			for (Map.Entry<BlockPos, BlockState> e : cells.entrySet()) {
				BlockState have = h.getLevel().getBlockState(e.getKey());
				if (BuildPlan.same(have, e.getValue())) continue;
				if (wrong++ < 12) OpenNpc.LOG.info("[test] plan: at {} there is {}, the plan says {}", e.getKey(), have, e.getValue());
			}
			int dirt = BuildFarmGameTests.count(h, -16, 0, -16, 27, 24, 27, st -> st.is(Blocks.DIRT));
			OpenNpc.LOG.info("[test] plan: {} blocks, {} wrong, {} put in from farther than her reach, {} short, {} pillar blocks left, {} ticks, events {}", cells.size(), wrong, job.far(), job.shortBy(), dirt, h.getTick(), ev);
			h.assertTrue(cells.size() == 904, "the plan has its 904 blocks (" + cells.size() + ")");
			h.assertTrue(wrong == 0, "every block of the plan is in its place (" + wrong + " are not)");
			h.assertTrue(dirt == 0, "her pillars are gone (" + dirt + " blocks of dirt left)");
			h.assertTrue(job.far() <= cells.size() / 20, "nearly all of it went in from within her reach (" + job.far() + " did not)");
			h.assertTrue(ev.stream().anyMatch(e -> e.startsWith("task_done") && e.contains("built a pink two-floor cherry house")), "she says she built it: " + ev);
			h.assertTrue(ev.stream().filter(e -> e.startsWith("task_progress")).count() == 5, "she said so each time a part was done: " + ev);
			h.assertTrue(s.ana().getMainHandItem().isEmpty() && s.ana().bag().isEmpty(), "none of the free blocks stayed with her: " + s.ana().bag());
		});
	}

	/**
	 * Uneven ground: a grass bank with a ridge of rock across it and a ditch through it, wherever the house could go in front of
	 * him. She takes the bank's level, digs the ridge away where the house stands, fills the ditch under its floor, and builds
	 * the whole house on top (the old way turned down every spot here: more than two blocks up or down).
	 */
	@GameTest(environment = "opennpc-test:build_hill", maxTicks = 60000)
	public void builds_on_uneven_ground(GameTestHelper h) throws Exception {
		List<String> ev = new ArrayList<>();
		var s = JobGameTests.scene(h, ev);
		sky(h);
		for (int x = -16; x <= 27; x++) for (int z = -16; z <= 27; z++) {
			if (x == 4 || x == 5) continue;   // (the ditch, down to the stone)
			h.setBlock(x, 0, z, Blocks.DIRT);
			h.setBlock(x, 1, z, Blocks.DIRT);
			h.setBlock(x, 2, z, Blocks.GRASS_BLOCK);
			if (x == 0 || x == 1) for (int y = 3; y <= 5; y++) h.setBlock(x, y, z, Blocks.STONE);   // (the ridge)
		}
		Vec3 him = h.absoluteVec(new Vec3(-12, 3, 5)), her = h.absoluteVec(new Vec3(-10, 3, 2));
		s.owner().snapTo(him.x, him.y, him.z, 0, 0);
		s.ana().snapTo(her.x, her.y, her.z, 0, 0);
		s.level().getChunkSource().move(s.owner());
		BlockPos a = h.absolutePos(new BlockPos(-12, 3, 5)), b = h.absolutePos(new BlockPos(0, 3, 5));
		s.ownerFacing(Direction.getApproximateNearest(b.getX() - a.getX(), 0, b.getZ() - a.getZ()).toYRot());
		BuildPlan job = BuildPlan.create(s.ana(), true, "cherry_house", null, "yes");
		List<String> doing = new ArrayList<>();
		h.runAfterDelay(2, () -> s.ana().startJob(job));
		h.onEachTick(() -> {
			if (s.ana().job() == job && (h.getTick() % 20 == 0 || doing.isEmpty())) { String d = s.ana().doing(); if (doing.isEmpty() || !doing.get(doing.size() - 1).equals(d)) doing.add(d); }
		});
		JobGameTests.when(h, s, () -> {
			Map<BlockPos, BlockState> cells = job.cells();
			int wrong = 0, ridge = 0, hole = 0;
			for (Map.Entry<BlockPos, BlockState> e : cells.entrySet()) if (!BuildPlan.same(h.getLevel().getBlockState(e.getKey()), e.getValue())) wrong++;
			BlockPos o = job.origin();
			for (BlockPos p : cells.keySet()) {
				if (p.getY() != o.getY()) continue;
				for (int y = 0; y < 3; y++) {   // (under each block of the floor: no hole down to the stone)
					BlockPos under = p.below(y + 1);
					if (under.getY() < h.absolutePos(new BlockPos(0, 0, 0)).getY()) break;
					if (h.getLevel().getBlockState(under).isAir()) hole++;
				}
			}
			for (BlockPos p : BlockPos.betweenClosed(o, o.offset(14, 2, 14)))
				if (h.getLevel().getBlockState(p).is(Blocks.STONE) && !cells.containsKey(p)) ridge++;
			OpenNpc.LOG.info("[test] hill: built at {} (bank top {}), {} wrong, {} of the ridge left, {} holes under the floor, {} far, events {}, doing {}", o, h.absolutePos(new BlockPos(0, 2, 0)).getY(), wrong, ridge, hole, job.far(), ev, doing);
			h.assertTrue(ev.stream().anyMatch(e -> e.startsWith("task_done")), "she built it: " + ev);
			h.assertTrue(o.getY() == h.absolutePos(new BlockPos(0, 3, 0)).getY(), "on the bank's level (" + o + ")");
			h.assertTrue(wrong == 0, "every block of the plan is in its place (" + wrong + " are not)");
			h.assertTrue(ridge == 0, "the ridge is dug away where the house stands (" + ridge + " blocks of it left)");
			h.assertTrue(hole == 0, "the ditch is filled under the floor (" + hole + " holes)");
			h.assertTrue(doing.stream().anyMatch(d -> d.contains("blocks to dig away") && d.contains("of ground to fill in")), "she says how much digging and filling it takes: " + doing);
			h.assertTrue(job.goesOnAlone(), "she would go on with it if he walked off (the land around her kept running)");
		});
	}

	@GameTest(environment = "opennpc-test:build_talk", maxTicks = 2400)
	public void only_the_owner_saying_stop_ends_the_build(GameTestHelper h) throws Exception {
		List<String> ev = new ArrayList<>();
		var s = JobGameTests.scene(h, ev);
		sky(h);
		ownerLooksAcross(h, s);
		CompanionBody body = new CompanionBody(s::ana, s::owner, () -> "Ana", () -> "Tester", line -> {}, p -> null);
		body.freeBlocks = () -> "yes";
		h.runAfterDelay(2, () -> h.assertTrue(body.command("build_house", new JsonObject(), true).ok(), "asked for a house, she starts the cherry house"));
		int[] at = {0};
		h.onEachTick(() -> {
			if (h.getTick() == 600) {
				h.assertTrue(s.ana().job() instanceof BuildPlan, "she is building: " + s.ana().doing());
				at[0] = ((BuildPlan) s.ana().job()).placed();
				h.assertTrue(at[0] > 20, "blocks are going in (" + at[0] + ")");
				// what an AI might pick while they chat: none of it ends the build
				for (String a : List.of("follow", "come", "stay")) h.assertTrue(!body.command(a, new JsonObject(), true).ok(), a + " doesn't end a building he asked for");
				h.assertTrue(body.situation().get("doing now").contains("only stop_task or a new job ends it"), "and the AI is told so: " + body.situation().get("doing now"));
				h.assertTrue(!body.command("build_house", new JsonObject(), true).ok(), "asked again, she doesn't start over");
				for (String a : List.of("follow", "come", "stay", "stop_task")) h.assertTrue(!body.command(a, new JsonObject(), false).ok(), a + " picked by the AI itself doesn't end a job he gave");
				body.command("emote", new JsonObject(), true);
				h.assertTrue(s.ana().job() instanceof BuildPlan, "still building after all that");
			}
			if (h.getTick() == 1200) {
				int now = ((BuildPlan) s.ana().job()).placed();
				h.assertTrue(now > at[0] + 20, "and blocks kept going in (" + at[0] + " then " + now + ")");
				String doing = s.ana().doing();
				h.assertTrue(doing.contains(now + " of 904 blocks placed"), "what she says she is doing has the true count: " + doing);
				h.assertTrue(body.command("stop_task", new JsonObject(), true).ok() && s.ana().job() == null, "he says stop: she stops");
				int left = BuildFarmGameTests.count(h, -16, 0, -16, 27, 24, 27, st -> st.is(Blocks.DIRT));
				h.assertTrue(left == 0 && s.ana().getMainHandItem().isEmpty(), "and leaves no pillar or free block behind (" + left + ")");
				// told to build again, she carries on with the same house
				h.assertTrue(body.command("build_house", new JsonObject(), true).ok(), "asked again after stopping, she starts");
			}
			if (h.getTick() == 1260) {
				BuildPlan again = (BuildPlan) s.ana().job();
				OpenNpc.LOG.info("[test] talk: back on it with {} of {} placed", again.placed(), again.total());
				h.assertTrue(again.placed() > at[0], "the same house, where she left off (" + again.placed() + " already placed)");
				s.ana().stopJob(null);
				s.done();
			}
		});
	}

	/**
	 * He stops the build, they do something else together, and later she carries on where she left off: after another job, never
	 * as a new one when he is too far from it (she says where it is), and after the game is closed and opened again (her
	 * unfinished buildings go into the world's file as text and come back from it).
	 */
	@GameTest(environment = "opennpc-test:build_resume", maxTicks = 3000)
	public void stops_does_something_else_and_carries_on(GameTestHelper h) throws Exception {
		List<String> ev = new ArrayList<>();
		var s = JobGameTests.scene(h, ev);
		sky(h);
		ownerLooksAcross(h, s);
		CompanionBody body = new CompanionBody(s::ana, s::owner, () -> "Ana", () -> "Tester", line -> {}, p -> null);
		body.freeBlocks = () -> "yes";
		JsonObject pink = new JsonObject();
		pink.addProperty("plan", "a pink house");
		JsonObject goOn = new JsonObject();
		goOn.addProperty("plan", "carry on");
		h.runAfterDelay(2, () -> h.assertTrue(body.command("build_house", pink, true).ok(), "asked for a pink house, she starts"));
		int[] at = {0};
		BlockPos[] spot = {null};
		h.onEachTick(() -> {
			long t = h.getTick();
			if (t == 500) {
				BuildPlan b = (BuildPlan) s.ana().job();
				at[0] = b.placed();
				spot[0] = b.origin();
				h.assertTrue(at[0] > 20, "blocks are going in (" + at[0] + ")");
				h.assertTrue(body.command("stop_task", new JsonObject(), true).ok() && s.ana().job() == null, "he says stop: she stops");
				String left = body.situation().getOrDefault("unfinished buildings", "");
				h.assertTrue(left.contains("\"a pink house\"") && left.contains(at[0] + " of 904 blocks placed") && left.contains("close enough to carry on"), "the AI is told what she left and where: " + left);
				// something else together: she hands him what she carries
				s.ana().addToBag(new ItemStack(Items.DIRT, 3));
				JsonObject give = new JsonObject();
				give.addProperty("item", "dirt");
				h.assertTrue(body.command("give_loot", give, true).ok() && s.ana().job() != null && !(s.ana().job() instanceof BuildPlan), "she does another job: " + s.ana().doing());
			}
			if (t == 800) {
				h.assertTrue(s.ana().job() == null, "the other job is over: " + s.ana().doing());
				// too far from it: she doesn't start one somewhere else, and says where it is
				h.assertTrue(body.command("stay", new JsonObject(), true).ok(), "she stays put while he walks off");
				s.ownerAt(-12, 120);
				var far = body.command("build_house", goOn, true);
				h.assertTrue(!far.ok() && far.reason().contains("too far") && far.reason().contains("north"), "far from it, she says where it is: " + far.reason());
				s.ownerAt(-12, 5);   // (back by it)
				h.assertTrue(body.command("follow", new JsonObject(), true).ok(), "she comes along again");
				// the game closed and opened again: only the world's file has her unfinished buildings, as text
				String file = new Gson().toJson(BuildPlan.unfinished(s.ana().getUUID()));
				BuildPlan.forget(s.ana().getUUID());
				h.assertTrue(BuildPlan.unfinished(s.ana().getUUID()).isEmpty(), "forgotten while the game is closed");
				BuildPlan.restore(s.ana().getUUID(), List.of(new Gson().fromJson(file, BuildPlan.Spot[].class)));
				h.assertTrue(body.command("build_house", goOn, true).ok(), "\"carry on\": she starts: " + s.ana().doing());
			}
			if (t == 860) {
				BuildPlan again = (BuildPlan) s.ana().job();
				OpenNpc.LOG.info("[test] resume: back on it at {} with {} of {} placed (stopped at {})", again.origin(), again.placed(), again.total(), at[0]);
				h.assertTrue(again.planName().equals("cherry_house") && spot[0].equals(again.origin()), "the same house on the same spot (" + again.origin() + ", was " + spot[0] + ")");
				h.assertTrue(again.placed() >= at[0], "where she left off: " + again.placed() + " already placed, " + at[0] + " when she stopped");
				s.ana().stopJob(null);
				s.done();
			}
		});
	}

	/** A little building, 5 wide and 3 deep, made of stone bricks: a pumpkin with its face to the front in the middle of the front, gold in the middle of the back. */
	static Plan hut(GameTestHelper h) throws Exception {
		java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("opennpc_hut");
		StringBuilder blocks = new StringBuilder();
		for (int x = 0; x < 5; x++) for (int z = 0; z < 3; z++) blocks.append("[").append(x).append(",0,").append(z).append(",0,0],");
		java.nio.file.Files.writeString(dir.resolve("hut.json"), "{\"name\":\"hut\",\"title\":\"a hut\",\"say\":\"a test hut\",\"description\":\"A hut.\",\"size\":[5,2,3],\"front\":\"south\",\"door\":[2,1,2],"
			+ "\"stages\":[\"the floor\"],\"palette\":[\"minecraft:stone_bricks\",\"minecraft:carved_pumpkin[facing=south]\",\"minecraft:gold_block\"],\"blocks\":[" + blocks + "[2,1,2,1,0],[2,1,0,2,0]]}");
		return Plan.load("hut", h.getLevel().holderLookup(net.minecraft.core.registries.Registries.BLOCK), dir);
	}

	/** How far a block is from him along his look's side of the world (x) and to the right of it (z), in blocks. */
	static double[] fromHim(Vec3 him, float yaw, BlockPos p) {
		Direction dir = Direction.fromYRot(yaw), right = dir.getClockWise();
		double dx = p.getX() + 0.5 - him.x, dz = p.getZ() + 0.5 - him.z;
		return new double[] {dx * dir.getStepX() + dz * dir.getStepZ(), dx * right.getStepX() + dz * right.getStepZ()};
	}

	/** Where the owner looks is where it goes, whichever way that is: the middle of the front on his line of sight, four blocks off, its face to him. */
	@GameTest(environment = "opennpc-test:build_ahead", maxTicks = 12000)
	public void goes_where_he_looks_with_its_front_to_him(GameTestHelper h) throws Exception {
		List<String> ev = new ArrayList<>();
		var s = JobGameTests.scene(h, ev);
		sky(h);
		s.ownerAt(5.3, 5.7);
		Plan hut = hut(h);
		float[] looks = {0, 90, 180, 270, 30, 130, 215, -40};
		int[] n = {-1};
		BuildPlan[] job = {null};
		h.onEachTick(() -> {
			if (s.ana().isRemoved() || h.getTick() < 3 || s.ana().job() != null) return;
			if (n[0] >= 0) {
				float yaw = looks[n[0]];
				Direction dir = Direction.fromYRot(yaw);
				h.assertTrue(ev.stream().filter(e -> e.startsWith("task_done")).count() == n[0] + 1, "looking " + yaw + ": she built it: " + ev);
				BlockPos face = null, gold = null;
				for (Map.Entry<BlockPos, BlockState> e : job[0].cells().entrySet()) {
					BlockState have = h.getLevel().getBlockState(e.getKey());
					h.assertTrue(BuildPlan.same(have, e.getValue()), "looking " + yaw + ": " + e.getKey() + " is " + have);
					if (have.is(Blocks.CARVED_PUMPKIN)) {
						face = e.getKey();
						h.assertTrue(have.getValue(net.minecraft.world.level.block.CarvedPumpkinBlock.FACING) == dir.getOpposite(), "looking " + yaw + ": the front looks back at him, not " + have);
					}
					if (have.is(Blocks.GOLD_BLOCK)) gold = e.getKey();
				}
				Vec3 him = s.owner().position();
				double[] f = fromHim(him, yaw, face), b = fromHim(him, yaw, gold);
				double line = 4 * Math.tan(Math.toRadians(net.minecraft.util.Mth.wrapDegrees(yaw - dir.toYRot())));   // (where his line of sight is, four blocks off)
				OpenNpc.LOG.info("[test] ahead: looking {} ({}): the front is {} blocks ahead and {} to the right (his look: {}), the back {} ahead", yaw, dir, f[0] - 0.5, f[1], line, b[0] + 0.5);
				h.assertTrue(f[0] - 0.5 >= 3.4 && f[0] - 0.5 <= 4.6, "looking " + yaw + ": the front starts four blocks ahead (" + (f[0] - 0.5) + ")");
				h.assertTrue(Math.abs(f[1] - line) <= 0.75, "looking " + yaw + ": the middle of the front is where he looks (" + f[1] + " to the right, his look is " + line + ")");
				h.assertTrue(b[0] > f[0] + 1.5, "looking " + yaw + ": the back is on the far side");
				for (BlockPos p : job[0].cells().keySet()) h.getLevel().setBlockAndUpdate(p, Blocks.AIR.defaultBlockState());
			}
			if (++n[0] >= looks.length) { s.done(); return; }
			s.ownerFacing(looks[n[0]]);
			job[0] = new BuildPlan(s.ana(), true, hut, "yes");
			s.ana().startJob(job[0]);
		});
	}

	/** It can't go where he looks: she builds nothing anywhere else, and says what is in the way; he looks at an open spot, and it goes there. */
	@GameTest(environment = "opennpc-test:build_blocked", maxTicks = 6000)
	public void never_goes_anywhere_else(GameTestHelper h) throws Exception {
		List<String> ev = new ArrayList<>();
		var s = JobGameTests.scene(h, ev);
		sky(h);
		for (int x = 8; x <= 27; x++) for (int z = -16; z <= 27; z++) h.setBlock(x, 0, z, Blocks.COBBLESTONE);
		s.ownerAt(5.5, 5.5);
		BlockPos a = h.absolutePos(new BlockPos(0, 0, 5)), b = h.absolutePos(new BlockPos(8, 0, 5));
		float blocked = Direction.getApproximateNearest(b.getX() - a.getX(), 0, b.getZ() - a.getZ()).toYRot();
		Plan hut = hut(h);
		int[] n = {0};
		h.onEachTick(() -> {
			if (s.ana().isRemoved() || h.getTick() < 3 || s.ana().job() != null) return;
			int bricks = BuildFarmGameTests.count(h, -16, -1, -16, 27, 6, 27, st -> st.is(Blocks.STONE_BRICKS)), planks = BuildFarmGameTests.count(h, -16, -1, -16, 27, 6, 27, st -> st.is(net.minecraft.tags.BlockTags.PLANKS));
			String last = ev.isEmpty() ? "" : ev.get(ev.size() - 1);
			switch (n[0]++) {
				case 0 -> { s.ownerFacing(blocked); s.ana().startJob(new BuildPlan(s.ana(), true, hut, "yes")); }
				case 1 -> {
					h.assertTrue(last.startsWith("task_failed") && last.contains("can't go where you are looking") && last.contains("Cobblestone") && last.contains("look toward an open spot"), "she says what is in the way: " + last);
					h.assertTrue(bricks == 0 && BuildPlan.unfinished(s.ana().getUUID()).isEmpty(), "and builds nothing anywhere else (" + bricks + " blocks)");
					s.ana().startJob(new opennpc.jobs.BuildHouse(s.ana(), true));
				}
				case 2 -> {
					h.assertTrue(last.startsWith("task_failed") && last.contains("can't go where you are looking") && last.contains("Cobblestone"), "the small house the same: " + last);
					h.assertTrue(planks == 0, "and nothing of it stands (" + planks + " planks)");
					for (int x = 8; x <= 27; x++) for (int z = -16; z <= 27; z++) { h.setBlock(x, 0, z, Blocks.AIR); h.setBlock(x, -2, z, Blocks.STONE); h.setBlock(x, -1, z, Blocks.WATER); }
					s.ana().startJob(new BuildPlan(s.ana(), true, hut, "yes"));
				}
				case 3 -> {
					h.assertTrue(last.startsWith("task_failed") && last.contains("there is water in the way") && bricks == 0, "over water she says so: " + last);
					s.ownerFacing(blocked + 180);
					s.ana().startJob(new BuildPlan(s.ana(), true, hut, "yes"));
				}
				default -> {
					h.assertTrue(last.startsWith("task_done") && bricks == 15, "he looks the other way, and it goes there: " + last);
					s.done();
				}
			}
		});
	}

	/** The owner asks for a building any way they like: she finds it by how each one looks, and says which there are when none fits. */
	@GameTest(environment = "opennpc-test:build_pick", maxTicks = 400)   // (a space of its own: a scene clears every companion near it)
	public void picks_the_building_from_loose_words(GameTestHelper h) throws Exception {
		List<String> ev = new ArrayList<>();
		var s = JobGameTests.scene(h, ev);
		sky(h);
		ownerLooksAcross(h, s);
		for (String said : List.of("pink house", "girl house", "the girly pink one", "Cherry House", "cherry_house", "the one with the balcony and lanterns"))
			h.assertTrue(Plan.pick(said, null).equals("cherry_house"), "\"" + said + "\" is the cherry house, not " + Plan.pick(said, null));
		for (String said : List.of("a little wooden hut", "small", "the small wooden one", "wooden", "little house"))
			h.assertTrue(Plan.pick(said, null).equals("small"), "\"" + said + "\" is the small wooden house, not " + Plan.pick(said, null));
		h.assertTrue(Plan.pick("a windmill", null).isEmpty(), "a windmill is none of them: " + Plan.pick("a windmill", null));
		// (each building's own words get that one and no other, said any way round: "can you build a pink house")
		for (Plan.About a : Plan.all(null)) {
			h.assertTrue(Plan.pick(a.say(), null).equals(a.name()), "\"" + a.say() + "\" is " + a.name() + ", not " + Plan.pick(a.say(), null));
			h.assertTrue(Plan.pick("can you build me " + a.say() + " please", null).equals(a.name()), "asked for \"" + a.say() + "\" in a sentence, it is " + a.name());
		}
		for (String said : List.of("", "a house", "house", "auto", "build me a house please"))
			h.assertTrue(!Plan.specific(said), "\"" + said + "\" doesn't say which, so the usual one is built");
		h.assertTrue(Plan.specific("pink house"), "\"pink house\" says which");
		CompanionBody body = new CompanionBody(s::ana, s::owner, () -> "Ana", () -> "Tester", line -> {}, p -> null);
		body.freeBlocks = () -> "yes";
		String told = body.actions().get("build_house");
		h.assertTrue(told.contains("cherry_house (\"a pink house\"): A cute, girly pink cottage") && told.contains("small (\"a little hut\"): A small plain wooden hut"), "the AI is told each one's words and how it looks: " + told);
		h.runAfterDelay(2, () -> {
			JsonObject windmill = new JsonObject();
			windmill.addProperty("plan", "a windmill");
			var no = body.command("build_house", windmill, true);
			h.assertTrue(!no.ok() && no.reason().contains("there is") && no.reason().contains("cherry_house"), "asked for one there isn't, she says which there are: " + no.reason());
			JsonObject girl = new JsonObject();
			girl.addProperty("plan", "girl house");
			h.assertTrue(body.command("build_house", girl, true).ok(), "\"girl house\": she starts");
			h.assertTrue(s.ana().job() instanceof BuildPlan b && b.planName().equals("cherry_house"), "and it is the cherry house: " + s.ana().doing());
			s.ana().stopJob(null);
			s.done();
		});
	}
}
