package opennpc.jobs;

import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import opennpc.entity.CompanionEntity;

/**
 * Where the owner is looking from where he stands: that is where a building goes, so he picks the place by standing and
 * looking. The middle of its front goes on his line of sight, and the front looks back at him.
 *
 * Buildings only turn a quarter at a time, so {@code dir} is the side of the world nearest to his look, and {@code slant} is
 * how far his look strays from it: blocks to the right for each block ahead (-1 to 1; 0 looking straight along it).
 */
record Ahead(Vec3 from, Direction dir, double slant) {
	/** The nearest and the farthest a building starts from him, in blocks. */
	static final int NEAREST = 4, FARTHEST = 12;

	/** From the owner (from her, when he isn't in this world). */
	static Ahead of(CompanionEntity c, Level level) {
		ServerPlayer o = c.owner();
		return of(o != null && o.level() == level ? o : c);
	}

	static Ahead of(LivingEntity who) {
		Direction dir = Direction.fromYRot(who.getYRot());
		return new Ahead(who.position(), dir, Math.tan(Math.toRadians(Mth.wrapDegrees(who.getYRot() - dir.toYRot()))));
	}

	/** The point {@code deeper} blocks into a building whose front starts {@code gap} blocks from him, across the middle of it. */
	Vec3 at(int gap, double deeper) {
		Direction right = dir.getClockWise();
		double along = gap + deeper, across = gap * slant;
		return from.add(dir.getStepX() * along + right.getStepX() * across, 0, dir.getStepZ() * along + right.getStepZ() * across);
	}

	/** The side of the building that is its front: the one toward him. */
	Direction front() { return dir.getOpposite(); }
}
