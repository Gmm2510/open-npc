package opennpc.test;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.Difficulty;
import opennpc.OpenNpc;
import opennpc.jobs.Versions;
import org.jspecify.annotations.Nullable;

/**
 * A scripted scene for before-and-after recordings, only when opennpc_scene.flag is in the PC's temp folder (it holds the AI
 * address to use, for example a voice app's test copy). The same moments at the same times on any build, each written to
 * opennpc_scene.jsonl in the PC's temp folder with the PC's clock in ms: calm, a husk attacks him, his health drops low, the husk
 * dies (a close call), she dies and comes back, he picks up diamonds, he dies. It first writes "ready" and waits for the app's
 * call and its events key (up to 2 minutes), so nothing before the scene counts. Nothing is checked.
 *
 *   echo http://127.0.0.1:41761/v1 > %TEMP%\opennpc_scene.flag ; gradlew runClientGameTest
 */
public class CompanionSceneTest implements FabricClientGameTest {
	static @Nullable Path flag() {
		Path f = Path.of(System.getProperty("java.io.tmpdir"), "opennpc_scene.flag");
		return Files.exists(f) ? f : null;
	}

	private Path beats;

	private void beat(String key, String text) {
		JsonObject j = new JsonObject();
		j.addProperty("at", System.currentTimeMillis());
		j.addProperty("key", key);
		j.addProperty("text", text);
		try { Files.writeString(beats, j + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); } catch (Exception e) { OpenNpc.LOG.warn("scene: {}", e.getMessage()); }
		OpenNpc.LOG.info("[scene] {}: {}", key, text);
	}

	/**
	 * A husk 9 blocks ahead of him and 3 to the side, going for him at once, tough enough (40 health, Resistance IV for 20 s) that
	 * she can't kill it before the scene does: summoned near her, a plain husk died to her in two seconds, before it went for him.
	 */
	private static void huskAttacks(TestSingleplayerContext sp) {
		sp.getServer().runOnServer(server -> {
			ServerPlayer p = server.getPlayerList().getPlayers().get(0);
			ServerLevel level = (ServerLevel) p.level();
			// (by id: the Java names of the entity types moved in Minecraft 26.3)
			Mob husk = (Mob) Versions.entityType("husk").create(level, EntitySpawnReason.COMMAND);
			if (husk == null) return;
			double yaw = Math.toRadians(p.getYRot()), lx = -Math.sin(yaw), lz = Math.cos(yaw);   // (the way he faces, flat)
			husk.snapTo(p.getX() + lx * 9 - lz * 3, p.getY(), p.getZ() + lz * 9 + lx * 3, p.getYRot() + 180, 0);
			husk.getAttribute(Attributes.MAX_HEALTH).setBaseValue(40);
			husk.setHealth(40);
			husk.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, 20 * 20, 3));
			level.addFreshEntity(husk);
			husk.setTarget(p);
		});
	}

	/**
	 * The game fills the screen for the recording. Looked up by name: Minecraft 26.3 draws through a new graphics layer, and
	 * where its window has no such switch the scene runs in the window.
	 */
	private static void fillScreen(Minecraft mc) {
		try {
			Object w = Minecraft.class.getMethod("getWindow").invoke(mc);
			if (!(boolean) w.getClass().getMethod("isFullscreen").invoke(w)) w.getClass().getMethod("toggleFullScreen").invoke(w);
		} catch (ReflectiveOperationException | ClassCastException e) {
			OpenNpc.LOG.warn("scene: no full screen ({})", e.toString());
		}
	}

	/** Whether the app's call takes game events now; null on a build without game events. */
	private static @Nullable Boolean eventsOn() {
		try {
			if (OpenNpc.manager() == null) return false;
			Object brain = OpenNpc.manager().brain();
			Object events = brain.getClass().getField("events").get(brain);
			return (Boolean) events.getClass().getMethod("on").invoke(events);
		} catch (NoSuchFieldException e) { return null; } catch (Exception e) { return false; }
	}

	// A test runs the game a tick at a time, as fast as it can; the scene paces it to 20 ticks a second so it plays at real speed.
	private long next;

	private void tick(ClientGameTestContext ctx) {
		ctx.waitTicks(1);
		long now = System.currentTimeMillis();
		if (next == 0 || now - next > 1000) next = now;   // (more than a second behind: carry on from now, no rush to catch up)
		next += 50;
		long d = next - System.currentTimeMillis();
		if (d > 0) try { Thread.sleep(d); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
	}

	private void ticks(ClientGameTestContext ctx, int n) { for (int i = 0; i < n; i++) tick(ctx); }

	private void until(ClientGameTestContext ctx, long at) { while (System.currentTimeMillis() < at) tick(ctx); }

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Path f = flag();
		if (f == null) return;
		String url;
		try { url = Files.readString(f, StandardCharsets.UTF_8).trim(); } catch (Exception e) { throw new RuntimeException(e); }
		beats = Path.of(System.getProperty("java.io.tmpdir"), "opennpc_scene.jsonl");
		try { Files.deleteIfExists(beats); } catch (Exception ignored) {}
		CompanionClientTest.writeConfig(url);
		ctx.getInput().resizeWindow(1280, 720);
		try (TestSingleplayerContext sp = ctx.worldBuilder().adjustSettings(s -> {
			s.setGameMode(WorldCreationUiState.SelectedGameMode.SURVIVAL);
			s.setDifficulty(Difficulty.NORMAL);
			s.setAllowCommands(true);
		}).create()) {
			CompanionClientTest.waitForChunksRender(sp);
			sp.getServer().runCommand("time set 1000");
			sp.getServer().runCommand("weather clear");
			sp.getServer().runCommand("gamerule spawn_mobs false");
			sp.getServer().runCommand("gamerule send_command_feedback false");   // (no command lines in the chat)
			ctx.waitFor(mc -> CompanionClientTest.ana(mc) != null, 1200);
			ctx.waitFor(mc -> { var a = CompanionClientTest.ana(mc); return a != null && a.distanceTo(mc.player) < 6; }, 600);
			CompanionClientTest.faceAna(ctx);
			ctx.runOnClient(CompanionSceneTest::fillScreen);

			// the app's call starts now; the scene waits for its events key
			beat("ready", "the game is ready; the call can start");
			long until = System.currentTimeMillis() + 120000;
			// (a build without game events has nothing to wait for: it gives the call 10 seconds)
			boolean lane = eventsOn() != null;
			if (!lane) until = System.currentTimeMillis() + 10000;
			while (System.currentTimeMillis() < until && !Boolean.TRUE.equals(eventsOn())) ticks(ctx, 10);
			OpenNpc.LOG.info("[scene] events lane: {}, key: {}", lane, eventsOn());
			ticks(ctx, 160);

			long t0 = System.currentTimeMillis();
			beat("start", "calm, in a grassy field with her");
			sp.getServer().runCommand("effect give @a resistance 1000 4 true");   // (he can't be hurt by the fights; the scene sets his health)
			sp.getServer().runCommand("effect give @e[type=opennpc:companion] resistance 40 4 true");   // (nor can she, until her own scripted death)

			until(ctx, t0 + 10000);
			huskAttacks(sp);
			beat("attack", "a husk attacks him");

			until(ctx, t0 + 18000);
			sp.getServer().runCommand("effect clear @a resistance");
			sp.getServer().runCommand("damage @p 17.5 minecraft:generic");
			sp.getServer().runCommand("effect give @a resistance 1000 4 true");
			beat("low", "his health drops to 2.5 of 20");

			until(ctx, t0 + 28000);
			sp.getServer().runCommand("kill @e[type=minecraft:husk]");
			beat("won", "the husk dies: a close call");

			until(ctx, t0 + 40000);
			sp.getServer().runCommand("execute at @e[type=opennpc:companion,limit=1] run summon husk ~3 ~ ~");
			until(ctx, t0 + 43000);
			sp.getServer().runCommand("kill @e[type=opennpc:companion]");
			beat("herdeath", "she dies");
			until(ctx, t0 + 44000);
			sp.getServer().runCommand("kill @e[type=minecraft:husk]");

			// (she comes back by herself about 10 seconds later)
			long back = System.currentTimeMillis() + 20000;
			ticks(ctx, 40);
			while (System.currentTimeMillis() < back && ctx.computeOnClient(mc -> CompanionClientTest.ana(mc) == null)) ticks(ctx, 5);
			beat("back", "she comes back");

			until(ctx, t0 + 64000);
			sp.getServer().runCommand("execute at @p run summon item ~ ~1 ~ {Item:{id:\"minecraft:diamond\",count:3}}");
			beat("loot", "he picks up 3 diamonds");

			until(ctx, t0 + 76000);
			sp.getServer().runCommand("effect clear @a resistance");
			sp.getServer().runCommand("kill @p");
			beat("hisdeath", "he dies");

			until(ctx, t0 + 90000);
			beat("end", "end of the scene");
		}
	}
}
