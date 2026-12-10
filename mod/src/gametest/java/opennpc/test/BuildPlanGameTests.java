package opennpc.test;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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
		for (String said : List.of("", "a house", "house", "auto", "build me a house please"))
			h.assertTrue(!Plan.specific(said), "\"" + said + "\" doesn't say which, so the usual one is built");
		h.assertTrue(Plan.specific("pink house"), "\"pink house\" says which");
		CompanionBody body = new CompanionBody(s::ana, s::owner, () -> "Ana", () -> "Tester", line -> {}, p -> null);
		body.freeBlocks = () -> "yes";
		String told = body.actions().get("build_house");
		h.assertTrue(told.contains("cherry_house: A cute, girly pink cottage") && told.contains("small: A small plain wooden hut"), "the AI is told how each one looks: " + told);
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
