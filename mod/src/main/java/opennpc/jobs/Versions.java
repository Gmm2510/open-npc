package opennpc.jobs;

import com.google.common.collect.AbstractIterator;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.PathType;
import java.lang.reflect.Method;
import java.util.Optional;

/**
 * The few things Minecraft names or shapes differently from one version to the next, written so the same code builds for
 * every version in versions.json: things are found by their game id ("minecraft:creeper"), which stays the same, instead of
 * by a Java name that moves.
 */
public final class Versions {
	private Versions() {}

	/** An entity type by its id ("creeper"). */
	public static EntityType<?> entityType(String id) {
		return BuiltInRegistries.ENTITY_TYPE.getOptional(Identifier.withDefaultNamespace(id)).orElseThrow();
	}

	/** A block tag by its id ("coal_ores"). */
	public static TagKey<Block> blockTag(String id) {
		return TagKey.create(Registries.BLOCK, Identifier.withDefaultNamespace(id));
	}

	/** A sound from SoundEvents, whichever of the two ways the game's version lists it. */
	public static SoundEvent sound(SoundEvent sound) {
		return sound;
	}

	public static SoundEvent sound(Holder<SoundEvent> sound) {
		return sound.value();
	}

	/** A sound by its id ("block.wood.place"), for the ones whose Java name moved (the blocks' sounds, in 26.4). */
	public static SoundEvent sound(String id) {
		return BuiltInRegistries.SOUND_EVENT.getOptional(Identifier.withDefaultNamespace(id)).orElseThrow();
	}

	/**
	 * The space of a trapdoor (and of a lily pad and a big dripleaf), as the path finder calls it: PathType.TRAPDOOR up to
	 * 26.3, renamed to DROP_DOWN in 26.4.
	 */
	public static PathType trapdoorSpace() {
		try {
			return PathType.valueOf("TRAPDOOR");
		} catch (IllegalArgumentException renamed) {
			return PathType.valueOf("DROP_DOWN");
		}
	}

	/**
	 * Plays the sound of hitting this block, at volume (the block's volume + 1) / 8 and half its pitch. A block's sounds are
	 * looked up by name: state.getSoundType() with getHitSound(), getVolume() and getPitch() up to 26.3; from 26.4
	 * state.getSounds(level) with hitSound() (which may be empty: then nothing plays), volume() and pitch().
	 */
	public static void playHitSound(ServerLevel level, BlockPos pos, BlockState state) {
		playBlockSound(level, pos, state, "getHitSound", "hitSound", 8.0F, 0.5F);
	}

	/**
	 * Plays the sound of putting this block down, at volume (the block's volume + 1) / 2 and 0.8 of its pitch: getPlaceSound()
	 * up to 26.3, placeSound() from 26.4.
	 */
	public static void playPlaceSound(ServerLevel level, BlockPos pos, BlockState state) {
		playBlockSound(level, pos, state, "getPlaceSound", "placeSound", 2.0F, 0.8F);
	}

	private static void playBlockSound(ServerLevel level, BlockPos pos, BlockState state, String oldName, String newName, float quieter, float pitchTimes) {
		try {
			Object sounds = SOUNDS_OLD ? SOUNDS.invoke(state) : SOUNDS.invoke(state, level);
			Object which = sounds.getClass().getMethod(SOUNDS_OLD ? oldName : newName).invoke(sounds);
			if (which instanceof Optional<?> maybe) which = maybe.orElse(null);
			if (which instanceof Holder<?> holder) which = holder.value();
			if (!(which instanceof SoundEvent sound)) return;
			float volume = (Float) sounds.getClass().getMethod(SOUNDS_OLD ? "getVolume" : "volume").invoke(sounds);
			float pitch = (Float) sounds.getClass().getMethod(SOUNDS_OLD ? "getPitch" : "pitch").invoke(sounds);
			level.playSound(null, pos, sound, SoundSource.BLOCKS, (volume + 1.0F) / quieter, pitch * pitchTimes);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * What a block gives besides its drops when it breaks (experience from ores). Looked up by name:
	 * state.spawnAfterBreak(level, pos, tool, true) up to 26.3; from 26.4 it also takes who broke it.
	 */
	public static void spawnAfterBreak(BlockState state, ServerLevel level, BlockPos pos, ItemStack tool, Entity breaker) {
		try {
			if (SPAWN_AFTER_BREAK.getParameterCount() == 4) SPAWN_AFTER_BREAK.invoke(state, level, pos, tool, true);
			else SPAWN_AFTER_BREAK.invoke(state, level, pos, tool, true, breaker);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * What a command takes after its name: the rest of the line as text, or a number between two ends. From 26.4 the game
	 * has its own (StringArgument, DoubleArgument) and no longer takes the command library's, which it used up to 26.3; the
	 * game's own are looked up by name. Either way the value is read with context.getArgument(name, String.class or Double.class).
	 */
	public static ArgumentType<?> greedyString() {
		try {
			return (ArgumentType<?>) Class.forName("net.minecraft.commands.arguments.StringArgument").getMethod("greedyString").invoke(null);
		} catch (ClassNotFoundException older) {
			return StringArgumentType.greedyString();
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	public static ArgumentType<?> doubleArg(double min, double max) {
		try {
			return (ArgumentType<?>) Class.forName("net.minecraft.commands.arguments.DoubleArgument").getMethod("doubleArg", double.class, double.class).invoke(null, min, max);
		} catch (ClassNotFoundException older) {
			return DoubleArgumentType.doubleArg(min, max);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static final Method SOUNDS;
	private static final boolean SOUNDS_OLD;
	private static final Method SPAWN_AFTER_BREAK;

	static {
		Class<?> stateClass = BlockBehaviour.BlockStateBase.class;
		Method sounds;
		boolean old = true;
		Method spawn;
		try {
			try {
				sounds = stateClass.getMethod("getSoundType");
			} catch (NoSuchMethodException moved) {
				sounds = stateClass.getMethod("getSounds", LevelReader.class);
				old = false;
			}
			try {
				spawn = stateClass.getMethod("spawnAfterBreak", ServerLevel.class, BlockPos.class, ItemStack.class, boolean.class);
			} catch (NoSuchMethodException moved) {
				spawn = stateClass.getMethod("spawnAfterBreak", ServerLevel.class, BlockPos.class, ItemStack.class, boolean.class, Entity.class);
			}
		} catch (NoSuchMethodException e) {
			throw new ExceptionInInitializerError(e);
		}
		SOUNDS = sounds;
		SOUNDS_OLD = old;
		SPAWN_AFTER_BREAK = spawn;
	}

	/**
	 * The blocks around a spot, nearest first (by steps along the axes), out to reachX, reachY and reachZ: the same blocks in
	 * the same order as the game's own BlockPos.withinManhattan(origin, reachX, reachY, reachZ) up to 26.2. The spots it hands
	 * out are one changing BlockPos, so keep one with immutable().
	 */
	public static Iterable<BlockPos> withinManhattan(BlockPos origin, int reachX, int reachY, int reachZ) {
		int maxDepth = reachX + reachY + reachZ;
		int originX = origin.getX();
		int originY = origin.getY();
		int originZ = origin.getZ();
		return () -> new AbstractIterator<BlockPos>() {
			private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
			private int currentDepth;
			private int maxX;
			private int maxY;
			private int x;
			private int y;
			private boolean zMirror;

			@Override
			protected BlockPos computeNext() {
				if (zMirror) {
					zMirror = false;
					cursor.setZ(originZ - (cursor.getZ() - originZ));
					return cursor;
				}
				BlockPos found = null;
				while (found == null) {
					if (y > maxY) {
						x++;
						if (x > maxX) {
							currentDepth++;
							if (currentDepth > maxDepth) return endOfData();
							maxX = Math.min(reachX, currentDepth);
							x = -maxX;
						}
						maxY = Math.min(reachY, currentDepth - Math.abs(x));
						y = -maxY;
					}
					int z = currentDepth - Math.abs(x) - Math.abs(y);
					if (z <= reachZ) {
						zMirror = z != 0;
						found = cursor.set(originX + x, originY + y, originZ + z);
					}
					y++;
				}
				return found;
			}
		};
	}
}
