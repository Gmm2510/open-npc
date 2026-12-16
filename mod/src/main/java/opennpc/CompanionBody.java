package opennpc;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import java.util.function.Predicate;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import opennpc.brain.Brain;
import opennpc.entity.CompanionEntity;
import opennpc.jobs.BuildHouse;
import opennpc.jobs.CraftJob;
import opennpc.jobs.Farm;
import opennpc.jobs.Fight;
import opennpc.jobs.GatherWood;
import opennpc.jobs.Give;
import opennpc.jobs.ItemNames;
import opennpc.jobs.Mine;
import opennpc.jobs.PickUp;
import opennpc.jobs.Plan;
import opennpc.jobs.Work;
import org.jspecify.annotations.Nullable;

/**
 * What the AI sees of the companion (her situation, what she can do) and what it can make her do.
 * Main thread only.
 */
public final class CompanionBody implements Brain.Body {
	/** What she can do now, in the order the AI sees them. More come with later steps (jobs, building, farming). */
	public static final Map<String, String> ACTIONS;
	static {
		Map<String, String> a = new LinkedHashMap<>();
		a.put("follow", "stay close to the owner (the default; a job the owner gave goes on)");
		a.put("come", "walk over to the owner right now");
		a.put("stay", "wait right here until told to follow or come");
		a.put("emote", "a little wave and a hop");
		a.put("stop_task", "stop what you are doing and follow");
		a.put("attack", "fight the nearest hostile mob");
		a.put("guard", "guard the owner for two minutes");
		a.put("pick_up", "pick up items lying nearby");
		a.put("gather_wood", "chop trees and bring the owner the logs {n, wood}");
		a.put("mine_stone", "mine stone that shows, on hillsides or in caves {n}");
		a.put("mine_coal", "mine coal and bring it {n}");
		a.put("mine_iron", "mine iron ore and bring it {n}");
		a.put("mine_gold", "mine gold ore and bring it {n}");
		a.put("mine_diamonds", "mine diamonds and bring them {n}");
		a.put("make_tools", "craft a tool for yourself {item}, or for the owner {item, who: me}");
		a.put("craft_item", "craft something {item, n}, for the owner {who: me}");
		a.put("give_loot", "hand the owner items {item, n}; no item: everything you carry but your tools");
		a.put("build_house", "build a house where the owner is looking, its front facing them, start to finish; {plan} only if the owner names one");
		a.put("farm", "make a small field and plant it {n: squares, up to 25}");
		a.put("harvest", "pick the ripe crops around and plant them again");
		ACTIONS = java.util.Collections.unmodifiableMap(a);
	}

	private final Supplier<@Nullable CompanionEntity> companion;
	private final Supplier<@Nullable ServerPlayer> owner;
	private final Supplier<String> name;
	private final Supplier<String> ownerName;
	private final Consumer<String> chat;
	private final Function<ServerPlayer, @Nullable CompanionEntity> summon;
	public Runnable onCommand = () -> {};
	/** The house she builds when no plan is named ("auto", "small", or a plan's name), and when her blocks cost nothing ("creative", "yes", "no"). */
	public Supplier<String> house = () -> "auto", freeBlocks = () -> "creative";
	/** The folder with the owner's own plans, or null. */
	public java.nio.file.@Nullable Path plans;
	public Consumer<CompanionEntity> afterCommand = c -> {};

	public CompanionBody(Supplier<@Nullable CompanionEntity> companion, Supplier<@Nullable ServerPlayer> owner, Supplier<String> name,
		Supplier<String> ownerName, Consumer<String> chat, Function<ServerPlayer, @Nullable CompanionEntity> summon) {
		this.companion = companion;
		this.owner = owner;
		this.name = name;
		this.ownerName = ownerName;
		this.chat = chat;
		this.summon = summon;
	}

	@Override
	public String name() { return name.get(); }

	@Override
	public String owner() { return ownerName.get(); }

	@Override
	public Map<String, String> actions() {
		// (every building she can build, with how it looks, so the owner can ask for one any way: "the pink house", "girl house")
		Map<String, String> a = new LinkedHashMap<>(ACTIONS);
		a.put("build_house", "build a house or another building, start to finish, right where the owner is looking, its front facing them (they pick the place by looking at it). {plan}: only when the owner says which: the one"
			+ " whose words in quotes they said, else the one that fits their words best by how it looks: " + opennpc.jobs.Plan.choices(plans) + ". Just \"a house\": no {plan}."
			+ " To carry on with one she left unfinished (after a stop or another job): {plan: \"carry on\"}, or its words: she picks up where she left off");
		return a;
	}

	@Override
	public Map<String, String> situation() {
		Map<String, String> s = new LinkedHashMap<>();
		CompanionEntity c = companion.get();
		if (c == null) {
			s.put("where you are", "not in the world right now");
			return s;
		}
		Level level = c.level();
		s.put("your health", Math.round(c.getHealth()) + "/" + Math.round(c.getMaxHealth()));
		s.put("time", level.isBrightOutside() ? "day" : "night");
		if (level.isThundering()) s.put("weather", "thunderstorm");
		else if (level.isRaining()) s.put("weather", "rain");
		ServerPlayer o = owner.get();
		String on = owner();
		if (o == null) s.put(on.isEmpty() ? "the player" : on, "not online");
		else if (o.level() != level) s.put("distance to " + (on.isEmpty() ? "the player" : on), "in another dimension");
		else s.put("distance to " + (on.isEmpty() ? "the player" : on), Math.round(c.distanceTo(o)) + " blocks");
		// (only the monsters an attack would take on, by the fight's own rule: one she can't see, one too far from him, or a
		// creeper or enderman she never fights, made the AI ask for an attack that found nothing to fight)
		Map<String, Integer> hostile = new LinkedHashMap<>();
		if (level instanceof ServerLevel sl) for (LivingEntity e : Fight.inReach(sl, c, o)) {
			hostile.merge(e.getType().getDescription().getString().toLowerCase(), 1, Integer::sum);
		}
		if (!hostile.isEmpty()) {
			List<String> h = new ArrayList<>();
			hostile.forEach((k, v) -> h.add(v == 1 ? "a " + k : v + " " + k + "s"));
			s.put("hostile mobs nearby", String.join(", ", h));
		}
		String left = unfinished(c, o);
		if (!left.isEmpty()) s.put("unfinished buildings", left);
		s.put("doing now", c.doing() + (c.job() != null && c.job().byPlayer && c.job().keepsGoing() ? " (a job the owner gave: it goes on while you two talk, and only stop_task or a new job ends it)" : ""));
		List<String> tools = new ArrayList<>();
		List<String> carry = new ArrayList<>();
		Map<net.minecraft.world.item.Item, Integer> bag = c.bag();
		for (Map.Entry<net.minecraft.world.item.Item, Integer> e : bag.entrySet()) {
			String name = opennpc.jobs.Crafter.name(e.getKey());
			if (opennpc.jobs.CraftJob.isTool(new net.minecraft.world.item.ItemStack(e.getKey()))) tools.add(name);
			else carry.add(e.getValue() + " " + name);
		}
		s.put("your tools", tools.isEmpty() ? "none" : String.join(", ", tools));
		s.put("carrying", carry.isEmpty() ? "nothing" : String.join(", ", carry.subList(0, Math.min(8, carry.size()))));
		s.put("your height (y)", String.valueOf(c.getBlockY()));
		if (level.dimension() == Level.NETHER) s.put("where you are", "the Nether");
		else if (level.dimension() == Level.END) s.put("where you are", "the End");
		return s;
	}

	/** Asking to carry on with what she left unfinished: "carry on", "keep building", "finish it", "where you left off". */
	static final java.util.regex.Pattern GO_ON = java.util.regex.Pattern.compile(
		"\\b(carry on|carry it on|continue|resume|unfinished|keep (going|building|on)|go on|finish|left off|pick (it )?(back )?up|the rest of)\\b",
		java.util.regex.Pattern.CASE_INSENSITIVE);

	/** Her unfinished buildings, for the AI: "\"the grey stone tower\" (a small stone tower): 120 of 640 blocks placed, 40 blocks north, close enough to carry on". */
	private String unfinished(CompanionEntity c, @Nullable ServerPlayer o) {
		String world = opennpc.jobs.BuildPlan.world(c.level());
		net.minecraft.world.phys.Vec3 from = o != null && o.level() == c.level() ? o.position() : c.position();
		List<String> l = new ArrayList<>();
		for (opennpc.jobs.BuildPlan.Spot sp : opennpc.jobs.BuildPlan.unfinished(c.getUUID())) {
			if (c.job() instanceof opennpc.jobs.BuildPlan b && b.planName().equals(sp.plan) && b.origin() != null
				&& b.origin().getX() == sp.x && b.origin().getY() == sp.y && b.origin().getZ() == sp.z) continue;   // (the one she is on now)
			Plan.About a = Plan.about(sp.plan, plans);
			l.add("\"" + (a != null ? a.say() : sp.title) + "\" (" + sp.title + "): " + sp.placed + " of " + sp.total + " blocks placed, " + where(sp, from, world));
			if (l.size() == 3) break;
		}
		return String.join("; ", l);
	}

	/** Where an unfinished building is from someone: "40 blocks north-east, close enough to carry on", "in another world". */
	static String where(opennpc.jobs.BuildPlan.Spot sp, net.minecraft.world.phys.Vec3 from, String world) {
		if (!sp.world.equals(world)) return "in another world";
		double d = sp.distance(from);
		if (d < 1) return "right here";
		net.minecraft.world.phys.Vec3 m = sp.middle();
		String[] ways = {"south", "south-west", "west", "north-west", "north", "north-east", "east", "south-east"};
		double deg = Math.toDegrees(Math.atan2(-(m.x - from.x), m.z - from.z));   // (0 is south, +z; 90 west)
		String way = ways[(int) Math.round((((deg % 360) + 360) % 360) / 45.0) % 8];
		return Math.round(d) + " blocks " + way + (d < opennpc.jobs.BuildPlan.REACH ? ", close enough to carry on" : ", too far to carry on from here");
	}

	@Override
	public Brain.Result command(String action, JsonObject args, boolean byPlayer) {
		onCommand.run();
		CompanionEntity c = companion.get();
		ServerPlayer o = owner.get();
		if (c == null) {
			if (o == null || !(action.equals("come") || action.equals("follow") || action.equals("stop_task"))) return Brain.Result.no("not_in_the_world");
			c = summon.apply(o);
			if (c == null) return Brain.Result.no("no_room_near_you");
		}
		// (a job the owner gave is only ended by the owner: what the AI picks by itself, on a game event or in free time, never stops it)
		if (!byPlayer && c.job() != null && c.job().byPlayer && (action.equals("follow") || action.equals("come") || action.equals("stay") || action.equals("stop_task")))
			return Brain.Result.no("busy with " + c.doing());
		Work job = null;
		switch (action) {
			case "follow" -> {
				// (following is what she does anyway when she has nothing to do: it doesn't end a job the owner gave. "stop_task" does.)
				if (c.job() != null && c.job().byPlayer) return Brain.Result.no("busy with " + c.doing() + "; stop_task stops it");
				c.setMode(CompanionEntity.Mode.FOLLOW);
			}
			case "stop_task" -> c.setMode(CompanionEntity.Mode.FOLLOW);
			case "come", "stay" -> {
				// (a long job he gave, like a whole building, goes on while they talk: only "stop_task" or a new job ends it)
				if (c.job() != null && c.job().byPlayer && c.job().keepsGoing()) return Brain.Result.no("busy with " + c.doing() + "; stop_task stops it");
				c.setMode(action.equals("come") ? CompanionEntity.Mode.COME : CompanionEntity.Mode.STAY);
			}
			case "emote" -> c.emote();
			case "attack" -> job = new Fight(c, byPlayer, null, false);
			case "guard" -> job = new Fight(c, byPlayer, null, true);
			case "pick_up" -> job = new PickUp(c, byPlayer);
			case "gather_wood" -> job = new GatherWood(c, byPlayer, num(args, 8), wood(str(args, "wood") + " " + str(args, "item")), true);
			case "mine_stone" -> job = new Mine(c, byPlayer, Mine.Kind.STONE, num(args, 8), false);
			case "mine_coal" -> job = new Mine(c, byPlayer, Mine.Kind.COAL, num(args, 4), true);
			case "mine_iron" -> job = new Mine(c, byPlayer, Mine.Kind.IRON, num(args, 4), true);
			case "mine_gold" -> job = new Mine(c, byPlayer, Mine.Kind.GOLD, num(args, 4), true);
			case "mine_diamonds" -> job = new Mine(c, byPlayer, Mine.Kind.DIAMONDS, num(args, 2), true);
			case "make_tools", "craft_item" -> {
				String name = str(args, "item");
				Item it = name.isEmpty() && action.equals("make_tools") ? (c.count(st -> st.is(ItemTags.STONE_TOOL_MATERIALS)) >= 3 ? Items.STONE_PICKAXE : Items.WOODEN_PICKAXE) : ItemNames.item(name);
				if (it == null) return Brain.Result.no(name.isEmpty() ? "no_item_named" : "doesn't know " + name);
				job = new CraftJob(c, byPlayer, it, action.equals("make_tools") ? 1 : num(args, 1), "me".equals(str(args, "who")));
			}
			case "give_loot" -> {
				String name = str(args, "item");
				Predicate<ItemStack> which = name.isEmpty() ? st -> !CraftJob.isTool(st) : ItemNames.matcher(name);
				if (which == null) return Brain.Result.no("doesn't know " + name);
				if (c.count(which) == 0) return Brain.Result.no(name.isEmpty() ? "carrying_nothing" : "has no " + name);
				job = new Give(c, byPlayer, which, args.has("n") ? num(args, 0) : 0, name.isEmpty() ? "what she carries" : name);
			}
			case "build_house" -> {
				// the building the owner means, from their words and each plan's description ("the pink house" is the cherry house), else
				// the setting; "auto": the cherry house when her blocks cost nothing, else the small one she gets the wood for herself
				// ("carry on", "finish the palace": the one she left unfinished, picked up where she left off)
				String asked = str(args, "plan"), plan = "";
				boolean goOn = GO_ON.matcher(asked).find();
				String named = goOn ? GO_ON.matcher(asked).replaceAll(" ") : asked;
				ServerPlayer him = owner.get();
				net.minecraft.world.phys.Vec3 from = him != null && him.level() == c.level() ? him.position() : c.position();
				String world = opennpc.jobs.BuildPlan.world(c.level());
				if (opennpc.jobs.Plan.specific(named)) {
					plan = opennpc.jobs.Plan.pick(named, plans);
					if (plan.isEmpty()) return Brain.Result.no("no building like \"" + (asked.length() > 60 ? asked.substring(0, 60) : asked) + "\" (there is: " + opennpc.jobs.Plan.all(plans).stream().map(p -> "\"" + p.say() + "\" (" + p.name() + ")").collect(java.util.stream.Collectors.joining(", ")) + ")");
				}
				// (no building named, while she is on one he gave her: she keeps on with it, never swaps it for the usual one)
				if (plan.isEmpty() && c.job() != null && c.job().byPlayer && (c.job() instanceof opennpc.jobs.BuildPlan || c.job() instanceof BuildHouse))
					return Brain.Result.no("already " + c.doing());
				// (to carry on, she must be near what she left: never a new one somewhere else in its place)
				if (goOn && opennpc.jobs.BuildPlan.near(c.getUUID(), world, from, plan.isEmpty() ? null : plan) == null) {
					List<opennpc.jobs.BuildPlan.Spot> left = opennpc.jobs.BuildPlan.unfinished(c.getUUID());
					if (!plan.isEmpty()) { String p = plan; left.removeIf(sp -> !sp.plan.equals(p)); }
					if (left.isEmpty()) return Brain.Result.no("no unfinished " + (plan.isEmpty() ? "building" : plan) + " to carry on with");
					return Brain.Result.no("too far from it to carry on: " + where(left.get(0), from, world) + " (go there together, then ask again)");
				}
				// (no building named: an unfinished one near the owner is the one meant, picked up where she left off)
				if (plan.isEmpty()) {
					opennpc.jobs.BuildPlan.Spot near = opennpc.jobs.BuildPlan.near(c.getUUID(), world, from, null);
					if (near != null) plan = near.plan;
				}
				if (plan.isEmpty()) plan = opennpc.jobs.Plan.clean(house.get());
				if (plan.isEmpty() || plan.equals("auto")) plan = opennpc.jobs.BuildPlan.freeFor(c, freeBlocks.get()) ? "cherry_house" : "small";
				if (plan.equals("small") || plan.equals("small_house") || plan.equals("wooden") || plan.equals("small_wooden_house")) job = new BuildHouse(c, byPlayer);
				else if (c.job() instanceof opennpc.jobs.BuildPlan now && now.planName().equals(plan) && (now.byPlayer || !byPlayer)) return Brain.Result.no("already " + c.doing());
				else {
					try { job = opennpc.jobs.BuildPlan.create(c, byPlayer, plan, plans, freeBlocks.get()); }
					catch (Exception e) {
						OpenNpc.LOG.warn("[Open NPC] plan {} can't be read: {}", plan, e.toString());
						if (opennpc.jobs.Plan.exists(plan, plans)) return Brain.Result.no("the plan " + plan + " can't be read: " + e.getMessage());
						return Brain.Result.no("no plan named " + plan + " (there is: small, " + String.join(", ", opennpc.jobs.Plan.names(plans)) + ")");
					}
				}
			}
			case "farm" -> job = new Farm(c, byPlayer, num(args, 9), false);
			case "harvest" -> job = new Farm(c, byPlayer, 25, true);
			default -> { return Brain.Result.no("unknown"); }
		}
		if (job != null && !c.startJob(job)) return Brain.Result.no("busy with " + c.doing());
		afterCommand.accept(c);
		return Brain.Result.started();
	}

	@Override
	public void say(String text) {
		chat.accept(text);
	}

	static int num(JsonObject args, int dflt) {
		try { return args.has("n") ? Math.max(1, Math.min(640, (int) Math.round(args.get("n").getAsDouble()))) : dflt; } catch (Exception e) { return dflt; }
	}

	static String str(JsonObject args, String k) {
		try { return args.has(k) ? args.get(k).getAsString().trim().toLowerCase() : ""; } catch (Exception e) { return ""; }
	}

	static final List<String> WOODS = List.of("dark_oak", "pale_oak", "oak", "spruce", "birch", "jungle", "acacia", "mangrove", "cherry", "crimson", "warped");

	/** "birch logs" -> "birch"; anything else -> "" (any wood). */
	static String wood(String s) {
		String t = s.toLowerCase().replace(' ', '_');
		for (String w : WOODS) if (t.contains(w)) return w;
		return "";
	}

	/** True when the level the companion is in is this one (for tests and checks). */
	public boolean in(ServerLevel level) {
		CompanionEntity c = companion.get();
		return c != null && c.level() == level;
	}
}
