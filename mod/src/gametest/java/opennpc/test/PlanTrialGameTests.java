package opennpc.test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import opennpc.OpenNpc;
import opennpc.jobs.BuildPlan;
import opennpc.jobs.Plan;
import org.jspecify.annotations.Nullable;

/**
 * Plans she builds by herself in a real (headless) server, start to finish: every block where the plan puts it, her pillars gone,
 * nearly all of it put in from within her reach, a word at the end of each part, and none of the free blocks left with her.
 *
 * plan_trial tries a plan before it comes with the mod: only when opennpc_plan_trial.flag is in the PC's temp folder, one JSON
 * object {"plan": its name, "folder": the folder its file is in}. Without the flag there is nothing to try and it passes.
 *   gradlew runGameTest   (with -Dfabric-api.gametest.filter=opennpc-test:*_plan_trial in JAVA_TOOL_OPTIONS for that test alone)
 *
 * Each plan that comes with the mod (other than the cherry house, which BuildPlanGameTests covers) has a test of its own below.
 */
public class PlanTrialGameTests {
	static @Nullable JsonObject flag() {
		Path f = Path.of(System.getProperty("java.io.tmpdir"), "opennpc_plan_trial.flag");
		if (!Files.exists(f)) return null;
		try { return JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject(); } catch (Exception e) { throw new RuntimeException(e); }
	}

	// (each plan test has a test space of its own: tests that share one run side by side, and one scene's clearing would stop the other's build)
	@GameTest(environment = "opennpc-test:plan_trial", maxTicks = 100000)
	public void plan_trial(GameTestHelper h) throws Exception {
		JsonObject f = flag();
		if (f == null) { h.succeed(); return; }
		builds(h, f.get("plan").getAsString(), f.has("folder") ? Path.of(f.get("folder").getAsString()) : null);
	}

	// ---- the plans that come with the mod (added by hand or by the tools that ship one; keep the marks)
	// SHIPPED PLANS START
	// SHIPPED PLANS END

	/** She builds the plan by herself, in front of the owner, from blocks that cost nothing; then everything is checked. */
	static void builds(GameTestHelper h, String name, @Nullable Path folder) throws Exception {
		List<String> ev = new ArrayList<>();
		var s = JobGameTests.scene(h, ev);
		Plan plan = Plan.load(name, h.getLevel().holderLookup(Registries.BLOCK), folder);
		int top = Math.max(24, plan.sizeY + 14);   // (room over it for the pillars she climbs, and for the scene's own floor to stay clear)
		for (int x = -16; x <= 27; x++) for (int z = -16; z <= 27; z++) for (int y = 10; y <= top; y++) h.setBlock(x, y, z, Blocks.AIR);
		BuildPlanGameTests.ownerLooksAcross(h, s);
		BuildPlan job = BuildPlan.create(s.ana(), true, name, folder, "yes");
		h.runAfterDelay(2, () -> s.ana().startJob(job));
		h.onEachTick(() -> {
			if (h.getTick() % 2400 == 0 && s.ana().job() != null) OpenNpc.LOG.info("[trial] {}: t={} {}", name, h.getTick(), s.ana().doing());
		});
		JobGameTests.when(h, s, () -> {
			Map<BlockPos, BlockState> cells = job.cells();
			int wrong = 0;
			for (Map.Entry<BlockPos, BlockState> e : cells.entrySet()) {
				BlockState have = h.getLevel().getBlockState(e.getKey());
				if (BuildPlan.same(have, e.getValue())) continue;
				if (wrong++ < 12) OpenNpc.LOG.info("[trial] {}: at {} there is {}, the plan says {}", name, e.getKey(), have, e.getValue());
			}
			int dirt = BuildFarmGameTests.count(h, -16, 0, -16, 27, top, 27, st -> st.is(Blocks.DIRT));
			Set<Integer> stages = new HashSet<>();
			for (Plan.Piece q : plan.pieces) stages.add(q.stage());
			long told = ev.stream().filter(e -> e.startsWith("task_progress")).count();
			OpenNpc.LOG.info("[trial] {}: {} blocks, {} wrong, {} put in from farther than her reach, {} short, {} pillar blocks left, {} ticks, {} of {} parts told, done: {}",
				name, cells.size(), wrong, job.far(), job.shortBy(), dirt, h.getTick(), told, stages.size() - 1, ev.stream().filter(e -> e.startsWith("task_done")).findFirst().orElse("(none)"));
			h.assertTrue(cells.size() == plan.pieces.size(), "every block of the plan is in the job (" + cells.size() + " of " + plan.pieces.size() + ")");
			h.assertTrue(wrong == 0, "every block of the plan is in its place (" + wrong + " are not)");
			h.assertTrue(dirt == 0, "her pillars are gone (" + dirt + " blocks of dirt left)");
			h.assertTrue(job.far() <= Math.max(2, cells.size() / 20), "nearly all of it went in from within her reach (" + job.far() + " did not)");
			h.assertTrue(ev.stream().anyMatch(e -> e.startsWith("task_done") && e.contains("built " + plan.title)), "she says she built it: " + ev);
			h.assertTrue(told == stages.size() - 1, "she said so each time a part was done (" + told + " of " + (stages.size() - 1) + ")");
			h.assertTrue(s.ana().getMainHandItem().isEmpty() && s.ana().bag().isEmpty(), "none of the free blocks stayed with her: " + s.ana().bag());
		});
	}
}
