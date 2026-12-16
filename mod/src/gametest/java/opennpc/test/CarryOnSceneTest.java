package opennpc.test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Difficulty;
import opennpc.OpenNpc;
import opennpc.entity.CompanionEntity;
import opennpc.jobs.BuildPlan;
import org.jspecify.annotations.Nullable;

/**
 * She is building, the game is closed, and when it is opened again she carries on where she left off: a real game, with
 * pictures. Only when opennpc_carry_on.flag is in the PC's temp folder. The flag is one JSON object:
 *
 *   plan     the plan's name (cherry_house)
 *   out      the folder the pictures go in
 *   stop_at  how many blocks go in before the game is closed (300)
 *   cam      the view, [x, y, z, yaw, pitch, fov], counted from the house's lowest corner (as in HouseSceneTest)
 *   size     the pictures' size, [width, height] (1280 by 720 when left out)
 *   folder   a folder of plans to build from instead of the game's own (a plan not in the mod yet)
 *   far      how far the game draws, in chunks (8)
 *   finish   false: after she has carried on for carry_ticks (1200), she is stopped and the scene ends (a huge building)
 *
 * Out: 1_closing.png (the game about to be closed, the house part built), 2_opened_again.png (the world opened again, before
 * she is asked anything), 3_finished.png, saved.json (the world's own file, as the game left it), result.json.
 * While she builds the game runs as fast as it can (the tick command), so a whole house takes a minute or two.
 *
 *   gradlew runClientGameTest
 */
public class CarryOnSceneTest implements FabricClientGameTest {
	static @Nullable Path flag() {
		Path f = Path.of(System.getProperty("java.io.tmpdir"), "opennpc_carry_on.flag");
		return Files.exists(f) ? f : null;
	}

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Path flag = flag();
		if (flag == null) return;
		JsonObject opt;
		try { opt = JsonParser.parseString(Files.readString(flag, StandardCharsets.UTF_8)).getAsJsonObject(); } catch (Exception e) { throw new RuntimeException(e); }
		String planName = opt.has("plan") ? opt.get("plan").getAsString() : "cherry_house";
		Path out = Path.of(opt.has("out") ? opt.get("out").getAsString() : Path.of(System.getProperty("java.io.tmpdir"), "opennpc_carry_on").toString());
		int stopAt = opt.has("stop_at") ? opt.get("stop_at").getAsInt() : 300;
		@Nullable Path folder = opt.has("folder") ? Path.of(opt.get("folder").getAsString()) : null;
		boolean finish = !opt.has("finish") || opt.get("finish").getAsBoolean();
		int carryTicks = opt.has("carry_ticks") ? opt.get("carry_ticks").getAsInt() : 1200;
		int far = opt.has("far") ? Math.max(2, Math.min(32, opt.get("far").getAsInt())) : 8;
		double[] cam = {-4, 12, 40, 18, 10, 40};
		if (opt.has("cam")) { JsonArray a = opt.getAsJsonArray("cam"); for (int i = 0; i < 6 && i < a.size(); i++) cam[i] = a.get(i).getAsDouble(); }
		try { Files.createDirectories(out); } catch (Exception e) { throw new RuntimeException(e); }
		CompanionClientTest.writeConfig("http://127.0.0.1:9/v1");   // (no AI: the scene asks her itself, the way the AI would)
		int wide = 1280, high = 720;
		if (opt.has("size")) { wide = opt.getAsJsonArray("size").get(0).getAsInt(); high = opt.getAsJsonArray("size").get(1).getAsInt(); }
		ctx.getInput().resizeWindow(wide, high);
		ctx.runOnClient(mc -> {
			HouseSceneTest.hideGui(mc.options);
			mc.options.bobView().set(false);
			mc.options.fovEffectScale().set(0.0);
			mc.options.renderDistance().set(far);
		});
		JsonObject res = new JsonObject();
		res.addProperty("plan", planName);

		// 1. she builds part of it, and the game is closed
		Object save;
		Method opener;
		BlockPos origin;
		try (TestSingleplayerContext sp = ctx.worldBuilder().adjustSettings(s -> {
			s.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
			s.setDifficulty(Difficulty.PEACEFUL);
			s.setAllowCommands(true);
		}).create()) {
			HouseSceneTest.settle(ctx, sp);
			for (String c : new String[] {"time set 6000", "weather clear", "gamerule advance_time false", "gamerule doDaylightCycle false",
				"gamerule advance_weather false", "gamerule doWeatherCycle false", "gamerule send_command_feedback false"}) sp.getServer().runCommand(c);
			ctx.waitFor(mc -> CompanionClientTest.ana(mc) != null, 1200);
			BlockPos feet = sp.getServer().computeOnServer(server -> server.getPlayerList().getPlayers().get(0).blockPosition());
			sp.getServer().runCommand("tp @p " + (feet.getX() + 0.5) + " " + feet.getY() + " " + (feet.getZ() + 0.5) + " 180 0");
			ctx.waitFor(mc -> { var a = CompanionClientTest.ana(mc); return a != null && a.distanceTo(mc.player) < 8; }, 600);
			long asked = System.nanoTime();
			String started = sp.getServer().computeOnServer(server -> {
				if (folder != null) OpenNpc.manager().body().plans = folder;
				JsonObject args = new JsonObject();
				args.addProperty("plan", planName);
				var r = OpenNpc.manager().body().command("build_house", args, true);
				return r.ok() ? "" : r.reason();
			});
			if (!started.isEmpty()) throw new AssertionError("she didn't start: " + started);
			BuildPlan job = building(sp);
			if (job == null) throw new AssertionError("no build job");
			ctx.waitFor(mc -> job.origin() != null || !job.reason.isEmpty(), 20 * 60 * 30);
			res.addProperty("seconds_to_start", (System.nanoTime() - asked) / 1e9);
			if (job.origin() == null) throw new AssertionError("no spot for it: " + job.reason);
			origin = job.origin();
			OpenNpc.LOG.info("[carry on] she has a spot at {} after {} s", origin, res.get("seconds_to_start"));
			HouseSceneTest.view(ctx, sp, origin, cam);
			int startPlaced = job.placed(), startTicks = job.ticksTaken();
			long from = System.nanoTime();
			sp.getServer().runCommand("tick sprint 1000000");
			for (int t = 0; t < 20 * 60 * 60 && building(sp) == job && job.placed() < stopAt; t++) {
				if (t % 20 == 0) HouseSceneTest.hold(ctx, sp, origin, cam);
				if (t % 2000 == 0) OpenNpc.LOG.info("[carry on] {} of {} in, {} game ticks, {} s", job.placed(), job.total(), job.ticksTaken(), Math.round((System.nanoTime() - from) / 1e9));
				ctx.waitTicks(1);
			}
			sp.getServer().runCommand("tick sprint stop");
			double secs = (System.nanoTime() - from) / 1e9;
			res.addProperty("blocks_placed_in_test", job.placed() - startPlaced);
			res.addProperty("game_ticks_per_block", (job.ticksTaken() - startTicks) / (double) Math.max(1, job.placed() - startPlaced));
			res.addProperty("real_seconds_building", secs);
			if (building(sp) != job) throw new AssertionError("the build ended before the game was closed: " + job.result + job.reason);
			HouseSceneTest.hold(ctx, sp, origin, cam);
			ctx.waitTicks(20);
			HouseSceneTest.hold(ctx, sp, origin, cam);
			ctx.waitTicks(2);
			ctx.takeScreenshot(TestScreenshotOptions.of("1_closing").withDestinationDir(out).disableCounterPrefix());
			res.addProperty("placed_when_closed", job.placed());
			res.addProperty("total", job.total());
			res.addProperty("origin", origin.toShortString());
			// (the save of this world, found by what it does: the test kit's names can differ from one game version to the next)
			Method saveOf = null;
			Method open = null;
			for (Method m : TestSingleplayerContext.class.getMethods()) {
				if (m.getParameterCount() != 0) continue;
				for (Method o : m.getReturnType().getMethods())
					if (o.getParameterCount() == 0 && TestSingleplayerContext.class.isAssignableFrom(o.getReturnType())) { saveOf = m; open = o; }
				if (saveOf != null) break;
			}
			if (saveOf == null) throw new AssertionError("this test kit can't open a world again");
			try { save = saveOf.invoke(sp); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
			opener = open;
			OpenNpc.LOG.info("[carry on] closing the game with {} of {} blocks in", job.placed(), job.total());
		}   // (closing: the world is saved; her building goes into the world's file as unfinished, with how far along it is)

		// what the world's own file kept
		Path dir = null;
		for (Method m : opener.getDeclaringClass().getMethods())
			if (m.getParameterCount() == 0 && Path.class.isAssignableFrom(m.getReturnType())) {
				try { dir = (Path) m.invoke(save); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
			}
		if (dir != null) {
			try {
				String kept = Files.readString(dir.resolve("opennpc.json"), StandardCharsets.UTF_8);
				Files.writeString(out.resolve("saved.json"), kept, StandardCharsets.UTF_8);
				JsonObject k = JsonParser.parseString(kept).getAsJsonObject();
				if (!k.has("builds") || !k.getAsJsonArray("builds").toString().contains("\"" + planName + "\""))
					throw new AssertionError("the world's file doesn't have her unfinished building: " + kept);
				res.add("saved", k.getAsJsonArray("builds"));
			} catch (java.io.IOException e) { throw new RuntimeException(e); }
		}

		// 2. the game opened again: she carries on with it
		TestSingleplayerContext again;
		try { again = (TestSingleplayerContext) opener.invoke(save); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
		try (TestSingleplayerContext sp = again) {
			HouseSceneTest.settle(ctx, sp);
			ctx.waitFor(mc -> CompanionClientTest.ana(mc) != null, 1200);
			HouseSceneTest.view(ctx, sp, origin, cam);
			ctx.waitTicks(40);
			HouseSceneTest.hold(ctx, sp, origin, cam);
			ctx.waitTicks(2);
			ctx.takeScreenshot(TestScreenshotOptions.of("2_opened_again").withDestinationDir(out).disableCounterPrefix());
			String left = sp.getServer().computeOnServer(server -> OpenNpc.manager().body().situation().getOrDefault("unfinished buildings", ""));
			res.addProperty("told_after_opening", left);
			long again0 = System.nanoTime();
			String carried = sp.getServer().computeOnServer(server -> {
				if (folder != null) OpenNpc.manager().body().plans = folder;
				JsonObject args = new JsonObject();
				args.addProperty("plan", "carry on");
				var r = OpenNpc.manager().body().command("build_house", args, true);
				return r.ok() ? "" : r.reason();
			});
			if (!carried.isEmpty()) throw new AssertionError("asked to carry on, she didn't: " + carried);
			BuildPlan job = building(sp);
			if (job == null) throw new AssertionError("no build job after \"carry on\"");
			ctx.waitFor(mc -> job.origin() != null || !job.reason.isEmpty(), 20 * 60 * 30);
			res.addProperty("seconds_to_carry_on", (System.nanoTime() - again0) / 1e9);
			res.addProperty("origin_after_opening", String.valueOf(job.origin() == null ? null : job.origin().toShortString()));
			res.addProperty("placed_when_carried_on", job.placed());
			if (!origin.equals(job.origin())) throw new AssertionError("a new spot (" + job.origin() + "), not the one she left (" + origin + ")");
			if (job.placed() < res.get("placed_when_closed").getAsInt()) throw new AssertionError("started over: " + job.placed() + " in, " + res.get("placed_when_closed") + " when the game was closed");
			sp.getServer().runCommand("tick sprint 1000000");
			int before = job.placed();
			for (int t = 0; t < (finish ? 20 * 60 * 20 : carryTicks) && building(sp) == job && (finish || job.placed() < before + 200); t++) {
				if (t % 20 == 0) HouseSceneTest.hold(ctx, sp, origin, cam);
				ctx.waitTicks(1);
			}
			sp.getServer().runCommand("tick sprint stop");
			if (!finish && building(sp) == job) sp.getServer().runOnServer(server -> OpenNpc.manager().companion().stopJob(null));
			res.addProperty("result", job.result);
			res.addProperty("reason", job.reason);
			res.addProperty("placed", job.placed());
			res.addProperty("short", job.shortBy());
			res.addProperty("ticks_after_opening", job.ticksTaken());
			sp.getServer().runCommand("tp @e[type=opennpc:companion] " + (origin.getX() - 30) + " " + origin.getY() + " " + (origin.getZ() - 30));   // (she steps out of the picture)
			ctx.waitTicks(10);
			HouseSceneTest.view(ctx, sp, origin, cam);
			ctx.waitTicks(10);
			HouseSceneTest.hold(ctx, sp, origin, cam);
			ctx.waitTicks(2);
			ctx.takeScreenshot(TestScreenshotOptions.of(finish ? "3_finished" : "3_carried_on").withDestinationDir(out).disableCounterPrefix());
			String after = sp.getServer().computeOnServer(server -> OpenNpc.manager().body().situation().getOrDefault("unfinished buildings", ""));
			res.addProperty("unfinished_after", after);
		}
		try { Files.writeString(out.resolve("result.json"), res.toString(), StandardCharsets.UTF_8); } catch (Exception e) { throw new RuntimeException(e); }
		OpenNpc.LOG.info("[carry on] {}", res);
		if (finish && (!res.get("result").getAsString().startsWith("built") || res.get("short").getAsInt() != 0))
			throw new AssertionError("she didn't finish it whole: " + res);
	}

	/** The building job she is on now, if any. */
	private static @Nullable BuildPlan building(TestSingleplayerContext sp) {
		return sp.getServer().computeOnServer(server -> {
			CompanionEntity c = OpenNpc.manager().companion();
			return c != null && c.job() instanceof BuildPlan b ? b : null;
		});
	}
}
