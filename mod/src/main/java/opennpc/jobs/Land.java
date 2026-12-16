package opennpc.jobs;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import opennpc.OpenNpc;
import org.jspecify.annotations.Nullable;

/**
 * Land far from the owner. The game keeps only the land near a player loaded, and runs only what is on it near him; land it
 * hasn't loaded reads as the bottom of the world. A big building reaches past that, so she loads what she needs the way the
 * game does for its own needs:
 *
 *   - land she looks over, or builds on, is asked for and stays loaded until she lets it go (as the land a player is joining
 *     on is), without running: nothing on it moves, so it costs little;
 *   - the land around her keeps running while she builds, refreshed every second (as the land under a thrown ender pearl is),
 *     so she goes on with a building even where the owner has walked away from.
 *
 * The game's calls for this are found by name (they are new, and may be named otherwise in another game version): without
 * them, land she reads is loaded at once when she reads it, and she builds only while the owner is near.
 */
final class Land {
	private static final @Nullable Method ADD, REMOVE;
	private static final @Nullable Object LOADING, PEARL;

	static {
		Method add = null, remove = null;
		Object loading = null, pearl = null;
		try {
			Class<?> type = Class.forName("net.minecraft.server.level.TicketType");
			Field l = type.getField("PLAYER_LOADING"), p = type.getField("ENDER_PEARL");
			loading = l.get(null);
			pearl = p.get(null);
			add = ServerChunkCache.class.getMethod("addTicketWithRadius", type, ChunkPos.class, int.class);
			remove = ServerChunkCache.class.getMethod("removeTicketWithRadius", type, ChunkPos.class, int.class);
		} catch (ReflectiveOperationException | RuntimeException e) {
			OpenNpc.LOG.info("[Open NPC] this game version can't keep land loaded for her ({}): she builds where the owner is", e.toString());
			add = remove = null;
			loading = pearl = null;
		}
		ADD = add;
		REMOVE = remove;
		LOADING = loading;
		PEARL = pearl;
	}

	private Land() {}

	/** True when this game version lets her keep land loaded. */
	static boolean works() { return ADD != null; }

	/** Asks for a piece of land (16 by 16 blocks, by its number) to be loaded and kept until {@link #release}: it comes over the next ticks. */
	static void ask(ServerLevel level, int cx, int cz) {
		if (ADD == null) return;
		try { ADD.invoke(level.getChunkSource(), LOADING, new ChunkPos(cx, cz), 0); } catch (ReflectiveOperationException | RuntimeException e) { OpenNpc.LOG.warn("[Open NPC] couldn't ask for land: {}", e.toString()); }
	}

	/** Lets a piece of land asked for go again (the game unloads it when no one needs it). */
	static void release(ServerLevel level, int cx, int cz) {
		if (REMOVE == null) return;
		try { REMOVE.invoke(level.getChunkSource(), LOADING, new ChunkPos(cx, cz), 0); } catch (ReflectiveOperationException | RuntimeException e) { OpenNpc.LOG.warn("[Open NPC] couldn't let land go: {}", e.toString()); }
	}

	/** True when a piece of land is loaded now. */
	static boolean ready(ServerLevel level, int cx, int cz) { return level.getChunkSource().hasChunk(cx, cz); }

	/** Loads a piece of land now, the game waiting for it (when it can't be asked for ahead). */
	static void now(ServerLevel level, int cx, int cz) { level.getChunk(cx, cz); }

	/** Keeps the land around a piece of land running for the next two seconds (call it every second). */
	static void keepRunning(ServerLevel level, int cx, int cz) {
		if (ADD == null) return;
		try { ADD.invoke(level.getChunkSource(), PEARL, new ChunkPos(cx, cz), 2); } catch (ReflectiveOperationException | RuntimeException e) { OpenNpc.LOG.warn("[Open NPC] couldn't keep land running: {}", e.toString()); }
	}
}
