package opennpc.test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import opennpc.OpenNpc;
import opennpc.entity.CompanionEntity;
import opennpc.jobs.BuildPlan;
import opennpc.jobs.Plan;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * A house from a plan in a real game, for pictures: only when opennpc_house.flag is in the PC's temp folder. The flag is one
 * JSON object:
 *
 *   mode   "still": the finished house is put there at once and looked at; "build": she builds it, a picture every few ticks
 *   plan   the plan's name (cherry_house)
 *   folder "still" only: the folder the plan's file is in, when it isn't one that comes with the mod
 *   out    the folder the pictures go in
 *   cams   the views, each [x, y, z, yaw, pitch, fov]: where the eyes are, counted from the house's lowest corner (x to the
 *          right and z toward you as you face its front, y up), yaw 0 looking straight at the front and more to the right,
 *          pitch down, fov as in the game's settings. "build" takes its pictures from the first.
 *   every  ticks between pictures while she builds (20 ticks are a second of the game)
 *   trees  true: cherry trees and petals around the spot
 *   time   the time of day (6000 is noon)
 *   size   the pictures' size, [width, height] (1280 by 720 when left out)
 *   far    how far he sees, in chunks (8 when left out)
 *   settle ticks to wait for the world to be drawn at each view (left out: until it is all drawn, up to a minute)
 *   video  the path of an ffmpeg program: "build" then makes one video, video.mp4 in the folder, a picture every tick (every is
 *          then 1), straight from the game's screen into ffmpeg, so it plays at the game's own speed at 20 pictures a second.
 *          Without it the pictures are files (frame_00000.png, ...), and each one takes a tick of its own as well.
 *   order  "scene" (left out): the scene asks for the house itself; "call": she is linked to an AI at ai_url (with ai_key) and
 *          waits for him to ask for it there (a voice app on a call). ready.json goes in the folder once she is by him, and
 *          progress.jsonl gets a line every few seconds of the build: the time, the count, and what she says she is doing.
 *
 * In "build" the owner asks for a house the way the AI would (the build_house action), then flies up to watch. When the job
 * ends, result.json in the folder says how it went: the game ticks it took, the blocks placed, and her own words for it.
 *
 *   gradlew runClientGameTest
 */
public class HouseSceneTest implements FabricClientGameTest {
	static @Nullable Path flag() {
		Path f = Path.of(System.getProperty("java.io.tmpdir"), "opennpc_house.flag");
		return Files.exists(f) ? f : null;
	}

	/**
	 * The build as one video: the picture on the game's screen goes straight into ffmpeg, with no picture files, and each picture's
	 * memory is freed as soon as it is written. (The test kit's own screenshot keeps every picture's memory, about 8 MB a picture at
	 * 1920 by 1080, so a long build runs the computer out of memory; it also waits a tick of its own for every picture.)
	 * grab() asks for the picture on screen now; the game writes it during its next frame, so a grab and a tick, over and over,
	 * make one picture per tick.
	 */
	static final class Recorder {
		final Process ff;
		final WritableByteChannel in;
		final int wide, high;
		volatile @Nullable Throwable failed;
		volatile int frames;
		CompletableFuture<Void> last = CompletableFuture.completedFuture(null);

		Recorder(String ffmpeg, Path video, int wide, int high, int fps) throws IOException {
			// (each picture goes as a plain BMP, which every ffmpeg build reads, even one without the raw video input)
			ProcessBuilder pb = new ProcessBuilder(ffmpeg, "-y", "-loglevel", "error", "-f", "image2pipe", "-c:v", "bmp",
				"-framerate", String.valueOf(fps), "-i", "-", "-c:v", "libx264", "-preset", "fast", "-threads", "2", "-crf", "17", "-pix_fmt", "yuv420p",
				"-movflags", "+faststart", video.toString());
			pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
			pb.redirectError(video.resolveSibling(video.getFileName() + ".log").toFile());
			this.ff = pb.start();
			this.in = Channels.newChannel(ff.getOutputStream());
			this.wide = wide;
			this.high = high;
			// a 32-bit BMP, top row first (a height below zero), with the same header every time
			int size = wide * high * 4;
			this.bmp = ByteBuffer.allocateDirect(54 + size).order(java.nio.ByteOrder.LITTLE_ENDIAN);
			bmp.put((byte) 'B').put((byte) 'M').putInt(54 + size).putInt(0).putInt(54);
			bmp.putInt(40).putInt(wide).putInt(-high).putShort((short) 1).putShort((short) 32).putInt(0).putInt(size).putInt(2835).putInt(2835).putInt(0).putInt(0);
		}

		private final ByteBuffer bmp;

		void grab(ClientGameTestContext ctx) {
			if (failed != null) throw new RuntimeException("the video failed after " + frames + " pictures", failed);   // (at once, not after the whole build)
			CompletableFuture<Void> done = new CompletableFuture<>();
			ctx.runOnClient(mc -> takePicture(mc, image -> write(image, done)));
			last = done;
		}

		private void write(NativeImage image, CompletableFuture<Void> done) {
			try (image) {
				if (failed == null) {
					if (image.getWidth() != wide || image.getHeight() != high) throw new IllegalStateException("the screen is " + image.getWidth() + " by " + image.getHeight() + ", not " + wide + " by " + high);
					// (the game keeps red, green, blue, alpha; a BMP wants blue, green, red, alpha)
					java.nio.IntBuffer src = MemoryUtil.memByteBuffer(image.getPointer(), wide * high * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer();
					for (int i = 0, n = wide * high; i < n; i++) {
						int abgr = src.get(i);
						bmp.putInt(54 + i * 4, (abgr & 0xFF00FF00) | ((abgr & 0xFF) << 16) | ((abgr >>> 16) & 0xFF));
					}
					ByteBuffer b = bmp.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN);
					b.clear();
					while (b.hasRemaining()) in.write(b);
					frames++;
				}
			} catch (Throwable t) {
				if (failed == null) failed = t;
			} finally {
				done.complete(null);
			}
		}

		/** Waits for the last picture, then ends the video. */
		void finish(ClientGameTestContext ctx) {
			CompletableFuture<Void> l = last;
			ctx.waitFor(mc -> l.isDone(), 200);
			try { in.close(); } catch (IOException e) { if (failed == null) failed = e; }
			try { ff.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
			if (failed != null) throw new RuntimeException("the video failed after " + frames + " pictures", failed);
			if (ff.exitValue() != 0) throw new RuntimeException("ffmpeg ended with " + ff.exitValue() + " after " + frames + " pictures");
		}
	}

	/**
	 * Takes the game's picture as it is now (Screenshot.takeScreenshot of its main picture) and hands it on. Looked up by name,
	 * so the test builds for every Minecraft version in versions.json: where the main picture comes from moved between versions.
	 */
	static void takePicture(Object mc, java.util.function.Consumer<NativeImage> then) {
		try {
			for (java.lang.reflect.Method shot : Screenshot.class.getMethods()) {
				if (!shot.getName().equals("takeScreenshot") || !java.lang.reflect.Modifier.isStatic(shot.getModifiers()) || shot.getParameterCount() != 2
					|| !shot.getParameterTypes()[1].isAssignableFrom(java.util.function.Consumer.class)) continue;
				Class<?> want = shot.getParameterTypes()[0];
				java.lang.reflect.Method main = null;
				for (java.lang.reflect.Method m : mc.getClass().getMethods())
					if (m.getParameterCount() == 0 && want.isAssignableFrom(m.getReturnType()) && (main == null || m.getName().equals("getMainRenderTarget"))) main = m;
				if (main == null) continue;
				shot.invoke(null, main.invoke(mc), then);
				return;
			}
		} catch (ReflectiveOperationException e) {
			throw new RuntimeException("the game's picture can't be taken", e);
		}
		throw new IllegalStateException("no way to take the game's picture in this Minecraft version");
	}

	/** The size of the game's picture, from one picture (on a scaled screen the window's own numbers can differ). */
	static int[] pictureSize(ClientGameTestContext ctx) {
		CompletableFuture<int[]> size = new CompletableFuture<>();
		ctx.runOnClient(mc -> takePicture(mc, image -> { try (image) { size.complete(new int[] {image.getWidth(), image.getHeight()}); } }));
		ctx.waitFor(mc -> size.isDone(), 200);
		return size.join();
	}

	/** Hides the game's own overlay for the pictures; looked up by name, so a version without the switch keeps its overlay. */
	static void hideGui(Object options) {
		try { options.getClass().getField("hideGui").setBoolean(options, true); }
		catch (ReflectiveOperationException e) { OpenNpc.LOG.info("[house] no hideGui switch in this version: the game's overlay stays in the pictures"); }
	}

	private static String str(JsonObject o, String k, String dflt) { return o.has(k) ? o.get(k).getAsString() : dflt; }
	private static int num(JsonObject o, String k, int dflt) { return o.has(k) ? o.get(k).getAsInt() : dflt; }

	private static String f(double v) { return String.format(Locale.ROOT, "%.3f", v); }

	/** The player's eyes at a view of the house (he hangs in the air, flying). */
	static void view(ClientGameTestContext ctx, TestSingleplayerContext sp, BlockPos origin, double[] cam) {
		hold(ctx, sp, origin, cam);
		ctx.runOnClient(mc -> mc.options.fov().set(Math.max(30, (int) Math.round(cam[5]))));   // (the game's setting stops at 30: a narrower view is cut out of the picture afterwards)
		ctx.waitTicks(5);
	}

	/** Puts him back at the view if he has drifted from it, flying on both sides (the client moves him: with its flying off he falls). */
	static void hold(ClientGameTestContext ctx, TestSingleplayerContext sp, BlockPos origin, double[] cam) {
		double x = origin.getX() + cam[0], y = origin.getY() + cam[1] - 1.62, z = origin.getZ() + cam[2];
		ctx.runOnClient(mc -> { if (mc.player != null) { mc.player.getAbilities().flying = true; mc.player.setDeltaMovement(0, 0, 0); } });
		boolean there = sp.getServer().computeOnServer(server -> {
			ServerPlayer p = server.getPlayerList().getPlayers().get(0);
			p.getAbilities().flying = true;
			p.onUpdateAbilities();
			return Math.abs(p.getX() - x) < 0.05 && Math.abs(p.getY() - y) < 0.05 && Math.abs(p.getZ() - z) < 0.05;
		});
		if (!there) sp.getServer().runCommand("tp @p " + f(x) + " " + f(y) + " " + f(z) + " " + f(180 + cam[3]) + " " + f(cam[4]));
	}

	/** A block state by its name, as plans write them ("pink_petals[flower_amount=3,facing=east]"). */
	private static BlockState state(ServerLevel level, String s) {
		try { return BlockStateParser.parseForBlock(level.holderLookup(Registries.BLOCK), s, false).blockState(); } catch (Exception e) { throw new RuntimeException(e); }
	}

	/**
	 * The grove's floor: pink petals over most of the grass, with tufts of grass among them. Not on the spot the
	 * house takes ({@code keepX0..keepX1}, {@code keepZ0..keepZ1}, counted in blocks from his feet), so the house goes up on bare grass.
	 */
	private static void petals(TestSingleplayerContext sp, BlockPos feet, int keepX0, int keepX1, int keepZ0, int keepZ1) {
		sp.getServer().runOnServer(server -> {
			ServerLevel level = (ServerLevel) server.getPlayerList().getPlayers().get(0).level();
			String[] face = {"north", "east", "south", "west"};
			int put = 0;
			for (int dx = -44; dx <= 44; dx++)
				for (int dz = -70; dz <= 26; dz++) {
					if (dx >= keepX0 && dx <= keepX1 && dz >= keepZ0 && dz <= keepZ1) continue;
					BlockPos p = feet.offset(dx, 0, dz);
					if (!level.getBlockState(p).isAir() || !level.getBlockState(p.below()).is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK)) continue;
					int h = Math.floorMod(dx * 73856093 ^ dz * 19349663, 1000);   // (the same floor every run)
					String s = h < 420 ? "pink_petals[flower_amount=" + (1 + h % 4) + ",facing=" + face[(h / 4) % 4] + "]" : h < 560 ? "short_grass" : null;
					if (s == null) continue;
					level.setBlock(p, state(level, s), Block.UPDATE_CLIENTS);
					put++;
				}
			OpenNpc.LOG.info("[house] the grove's floor: {} petals and tufts", put);
		});
	}

	/** The dirt path that runs from the porch's steps toward him (three wide). */
	private static void path(TestSingleplayerContext sp, BlockPos origin) {
		sp.getServer().runOnServer(server -> {
			ServerLevel level = (ServerLevel) server.getPlayerList().getPlayers().get(0).level();
			BlockState dirt = state(level, "dirt_path");
			for (int x = 3; x <= 5; x++)
				for (int z = 15; z <= 34; z++) {
					BlockPos g = origin.offset(x, -1, z);
					if (!level.getBlockState(g).is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK)) continue;
					level.setBlock(g.above(), net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
					level.setBlock(g, dirt, Block.UPDATE_CLIENTS);
				}
		});
	}

	/** settle: ticks to wait instead (0: wait for the world to be drawn). A flat world's far edge can keep the full wait going a minute each time. */
	private static int settleTicks = 0;

	/** Waits for the world around him to be drawn; a far view can take longer than the wait allows, and then it goes on anyway. */
	static void settle(ClientGameTestContext ctx, TestSingleplayerContext sp) {
		if (settleTicks > 0) { ctx.waitTicks(settleTicks); return; }
		try { CompanionClientTest.waitForChunksRender(sp); } catch (Throwable e) { OpenNpc.LOG.info("[house] the world was still being drawn after the wait: going on"); ctx.waitTicks(100); }
	}

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Path flag = flag();
		if (flag == null) return;
		JsonObject opt;
		try { opt = JsonParser.parseString(Files.readString(flag, StandardCharsets.UTF_8)).getAsJsonObject(); } catch (Exception e) { throw new RuntimeException(e); }
		String mode = str(opt, "mode", "build"), planName = str(opt, "plan", "cherry_house");
		Path out = Path.of(str(opt, "out", Path.of(System.getProperty("java.io.tmpdir"), "opennpc_house").toString()));
		int every = Math.max(1, num(opt, "every", 10));
		settleTicks = Math.max(0, num(opt, "settle", 0));
		List<double[]> cams = new ArrayList<>();
		if (opt.has("cams")) for (JsonElement e : opt.getAsJsonArray("cams")) {
			JsonArray a = e.getAsJsonArray();
			double[] c = new double[6];
			for (int i = 0; i < 6; i++) c[i] = a.get(i).getAsDouble();
			cams.add(c);
		}
		if (cams.isEmpty()) cams.add(new double[] {-4, 12, 40, 18, 10, 40});
		try { Files.createDirectories(out); } catch (Exception e) { throw new RuntimeException(e); }

		boolean byCall = str(opt, "order", "scene").equals("call");
		if (byCall) CompanionClientTest.writeConfig(str(opt, "ai_url", "http://127.0.0.1:9/v1"), str(opt, "ai_key", ""));
		else CompanionClientTest.writeConfig("http://127.0.0.1:9/v1");   // (no AI: the scene asks for the house itself)
		int wide = 1280, high = 720;
		if (opt.has("size")) { wide = opt.getAsJsonArray("size").get(0).getAsInt(); high = opt.getAsJsonArray("size").get(1).getAsInt(); }
		ctx.getInput().resizeWindow(wide, high);
		int far = Math.max(2, Math.min(32, num(opt, "far", 8)));   // (32 chunks: a palace seen from afar)
		ctx.runOnClient(mc -> {
			hideGui(mc.options);
			mc.options.bobView().set(false);
			mc.options.fovEffectScale().set(0.0);
			mc.options.renderDistance().set(far);
		});
		try (TestSingleplayerContext sp = ctx.worldBuilder().adjustSettings(s -> {
			s.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
			s.setDifficulty(Difficulty.PEACEFUL);
			s.setAllowCommands(true);
		}).create()) {
			settle(ctx, sp);
			sp.getServer().runCommand("time set " + num(opt, "time", 6000));
			sp.getServer().runCommand("weather clear");
			// (the light stays as it is for the whole build; the rule's name differs from one game version to the next)
			sp.getServer().runCommand("gamerule advance_time false");
			sp.getServer().runCommand("gamerule doDaylightCycle false");
			sp.getServer().runCommand("gamerule advance_weather false");
			sp.getServer().runCommand("gamerule doWeatherCycle false");
			sp.getServer().runCommand("gamerule send_command_feedback false");
			ctx.waitFor(mc -> CompanionClientTest.ana(mc) != null, 1200);

			// he stands on the ground looking north; the house goes up in front of him, its front toward him
			BlockPos feet = sp.getServer().computeOnServer(server -> server.getPlayerList().getPlayers().get(0).blockPosition());
			sp.getServer().runCommand("tp @p " + (feet.getX() + 0.5) + " " + feet.getY() + " " + (feet.getZ() + 0.5) + " 180 0");
			ctx.waitTicks(5);
			if (opt.has("trees") && opt.get("trees").getAsBoolean()) {
				int[][] at = {{-19, -11}, {-13, -24}, {-3, -31}, {12, -30}, {20, -20}, {19, -6}, {-22, -16}, {26, -12}, {4, -38}, {-12, -36}, {-24, -2}, {24, 2}};
				for (int[] t : at) sp.getServer().runCommand("place feature minecraft:cherry " + (feet.getX() + t[0]) + " " + feet.getY() + " " + (feet.getZ() + t[1]));
				for (int[] t : at) sp.getServer().runCommand("place feature minecraft:flower_cherry " + (feet.getX() + t[0] + 5) + " " + feet.getY() + " " + (feet.getZ() + t[1] + 4));
				// the ground of a cherry grove: its colors (grass, leaves, the bushes in the window boxes), and grass and petals all
				// around, but not on the spot the house takes (about 16 by 16 blocks just north of him) or just around it
				// (the low corner stays inside the world: a flat test world's ground is 4 blocks over its floor, and a corner under the floor
				// makes the command fail with nothing changed)
				int low = Math.max(feet.getY() - 4, sp.getServer().computeOnServer(server -> server.getPlayerList().getPlayers().get(0).level().getMinY()));
				for (int dx = -48; dx < 48; dx += 16)
					for (int dz = -80; dz < 32; dz += 16)
						sp.getServer().runCommand("fillbiome " + (feet.getX() + dx) + " " + low + " " + (feet.getZ() + dz) + " " + (feet.getX() + dx + 15) + " " + (feet.getY() + 27) + " " + (feet.getZ() + dz + 15) + " minecraft:cherry_grove");
				for (int dx = -36; dx <= 36; dx += 6)
					for (int dz = -50; dz <= 22; dz += 6) {
						if (dx > -18 && dx < 18 && dz > -30 && dz < 0) continue;
						int x = feet.getX() + dx + ((dx * 7 + dz * 3) & 3) - 1, z = feet.getZ() + dz + ((dx * 5 + dz * 11) & 3) - 1;
						sp.getServer().runCommand("place feature minecraft:" + (((dx + dz) / 6 & 1) == 0 ? "grass" : "flower_cherry") + " " + x + " " + feet.getY() + " " + z);
						if (((dx * 3 + dz) / 6 & 3) == 0) sp.getServer().runCommand("place feature minecraft:tall_grass " + x + " " + feet.getY() + " " + z);
					}
				petals(sp, feet, -8, 8, -19, -3);   // (the house's spot: 15 by 15 blocks, its front 4 blocks north of him, and one more all round)
				ctx.waitTicks(10);
			}

			if (mode.equals("still")) {
				BlockPos origin = sp.getServer().computeOnServer(server -> {
					ServerLevel level = (ServerLevel) server.getPlayerList().getPlayers().get(0).level();
					Plan plan;
					Path folder = opt.has("folder") ? Path.of(str(opt, "folder", "")) : OpenNpc.manager().body().plans;   // (the test game's own folder is emptied each run)
					try { plan = Plan.load(planName, level.holderLookup(Registries.BLOCK), folder); } catch (Exception e) { throw new RuntimeException(e); }
					BlockPos o = new BlockPos((int) Math.round(feet.getX() + 0.5 - plan.sizeX / 2.0), feet.getY(), (int) Math.round(feet.getZ() + 0.5 - 4 - plan.sizeZ));   // (the spot she picks herself, see BuildPlan.findSite)
					int quiet = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
					for (Plan.Piece q : plan.pieces) level.setBlock(o.offset(q.at()), q.state(), quiet);
					for (Plan.Piece q : plan.pieces) {
						BlockPos p = o.offset(q.at());
						BlockState s = Block.updateFromNeighbourShapes(q.state(), level, p);
						if (s.getBlock() == q.state().getBlock()) level.setBlock(p, s, quiet);
					}
					return o;
				});
				if (opt.has("trees") && opt.get("trees").getAsBoolean()) path(sp, origin);
				ctx.waitTicks(20);
				for (int i = 0; i < cams.size(); i++) {
					view(ctx, sp, origin, cams.get(i));
					settle(ctx, sp);
					hold(ctx, sp, origin, cams.get(i));   // (the wait can be long: he is put back where the view wants him)
					ctx.waitTicks(10);
					hold(ctx, sp, origin, cams.get(i));
					ctx.waitTicks(2);
					ctx.takeScreenshot(TestScreenshotOptions.of("still_" + i).withDestinationDir(out).disableCounterPrefix());
				}
				return;
			}

			// she builds it
			ctx.waitFor(mc -> { var a = CompanionClientTest.ana(mc); return a != null && a.distanceTo(mc.player) < 8; }, 600);
			if (byCall) {
				// (he asks for it on the call: the AI tells her; the scene only waits)
				try { Files.writeString(out.resolve("ready.json"), "{\"at\": " + System.currentTimeMillis() + "}", StandardCharsets.UTF_8); } catch (Exception e) { throw new RuntimeException(e); }
				OpenNpc.LOG.info("[house] ready: waiting for him to ask for the house on the call");
				int waited = 0, most = 20 * num(opt, "order_wait", 600);
				while (waited < most && !sp.getServer().computeOnServer(server -> { CompanionEntity c = OpenNpc.manager().companion(); return c != null && c.job() instanceof BuildPlan; })) { ctx.waitTicks(20); waited += 20; }
				if (waited >= most) throw new AssertionError("nobody asked her for a house in " + most / 20 + " s");
				OpenNpc.LOG.info("[house] she started a house after {} s of waiting", waited / 20);
			} else {
				String started = sp.getServer().computeOnServer(server -> {
					JsonObject args = new JsonObject();
					args.addProperty("plan", planName);
					var r = OpenNpc.manager().body().command("build_house", args, true);
					return r.ok() ? "" : r.reason();
				});
				if (!started.isEmpty()) throw new AssertionError("she didn't start: " + started);
			}
			ctx.waitTicks(10);
			BuildPlan job = sp.getServer().computeOnServer(server -> {
				CompanionEntity c = OpenNpc.manager().companion();
				return c != null && c.job() instanceof BuildPlan b ? b : null;
			});
			if (job == null || job.origin() == null) throw new AssertionError("no build job, or no spot for it");
			BlockPos origin = job.origin();
			if (opt.has("trees") && opt.get("trees").getAsBoolean()) path(sp, origin);
			view(ctx, sp, origin, cams.get(0));
			long t0 = System.currentTimeMillis();
			int ticks = 10, frame = 0;
			Recorder rec = null;
			if (opt.has("video")) {
				int[] wh = pictureSize(ctx);
				try { rec = new Recorder(str(opt, "video", "ffmpeg"), out.resolve("video.mp4"), wh[0], wh[1], 20); } catch (IOException e) { throw new RuntimeException(e); }
				every = 1;
			}
			List<String> said = new ArrayList<>();
			while (ticks < 20 * 60 * 90) {
				boolean busy = sp.getServer().computeOnServer(server -> { CompanionEntity c = OpenNpc.manager().companion(); return c != null && c.job() == job; });
				if (!busy) break;
				if (ticks % 20 == 0) hold(ctx, sp, origin, cams.get(0));   // (the camera stays put for the whole build)
				if (rec != null) { rec.grab(ctx); frame++; }
				else if (ticks % every == 0) ctx.takeScreenshot(TestScreenshotOptions.of(String.format(Locale.ROOT, "frame_%05d", frame++)).withDestinationDir(out).disableCounterPrefix());
				if (ticks % 600 == 0) said.add(ticks + ": " + sp.getServer().computeOnServer(server -> { CompanionEntity c = OpenNpc.manager().companion(); return c == null ? "" : c.doing(); }));
				if (byCall && ticks % 60 == 0) {
					// (the truth at this moment, for checking what she says about the build on the call)
					JsonObject p = new JsonObject();
					p.addProperty("at", System.currentTimeMillis());
					p.addProperty("ticks", ticks);
					p.addProperty("placed", job.placed());
					p.addProperty("total", job.total());
					String doingNow = sp.getServer().computeOnServer(server -> { CompanionEntity c = OpenNpc.manager().companion(); return c == null ? "" : c.doing(); });
					p.addProperty("doing", doingNow);
					try { Files.writeString(out.resolve("progress.jsonl"), p + "\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); } catch (Exception e) { throw new RuntimeException(e); }
				}
				ctx.waitTicks(1);
				ticks++;
			}
			// a second to settle, then the finished house from every view
			if (rec != null) {
				for (int i = 0; i < 40; i++) { rec.grab(ctx); frame++; ctx.waitTicks(1); }   // (two more seconds of the finished house)
				rec.finish(ctx);
				OpenNpc.LOG.info("[house] the video: {} pictures", rec.frames);
			} else for (int i = 0; i < 20; i++) { ctx.waitTicks(1); ctx.takeScreenshot(TestScreenshotOptions.of(String.format(Locale.ROOT, "frame_%05d", frame++)).withDestinationDir(out).disableCounterPrefix()); }
			sp.getServer().runCommand("tp @e[type=opennpc:companion] " + (origin.getX() - 30) + " " + origin.getY() + " " + (origin.getZ() - 30));   // (she steps out of the pictures)
			ctx.waitTicks(10);
			for (int i = 0; i < cams.size(); i++) {
				view(ctx, sp, origin, cams.get(i));
				ctx.waitTicks(10);
				hold(ctx, sp, origin, cams.get(i));
				ctx.waitTicks(2);
				ctx.takeScreenshot(TestScreenshotOptions.of("still_" + i).withDestinationDir(out).disableCounterPrefix());
			}
			JsonObject res = new JsonObject();
			res.addProperty("plan", planName);
			res.addProperty("ticks", job.ticksTaken());
			res.addProperty("seconds_at_normal_speed", job.ticksTaken() / 20);
			res.addProperty("placed", job.placed());
			res.addProperty("total", job.total());
			res.addProperty("from_farther_than_her_reach", job.far());
			res.addProperty("short", job.total() - job.placed());
			res.addProperty("result", job.result);
			res.addProperty("reason", job.reason);
			res.addProperty("frames", frame);
			res.addProperty("ticks_between_frames", every);
			res.addProperty("run_ms", System.currentTimeMillis() - t0);
			JsonArray lines = new JsonArray();
			for (String l : said) lines.add(l);
			res.add("doing", lines);
			try { Files.writeString(out.resolve("result.json"), res.toString(), StandardCharsets.UTF_8); } catch (Exception e) { throw new RuntimeException(e); }
			OpenNpc.LOG.info("[house] {}", res);
		}
	}
}
