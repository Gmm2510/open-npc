package opennpc.jobs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * A building, block by block: what goes where, and in what order she builds it.
 *
 * A plan is a JSON file. The ones that come with the mod are in data/opennpc/plans; your own go in config/opennpc/plans
 * (a file there with the same name wins):
 *
 *   { "name": "cherry_house", "title": "a pink two-floor cherry house",
 *     "say": "a pink house",           the words the owner says to get this one for sure: no other building has the same ones
 *     "description": "A cute pink cottage ...",   how it looks, in full: she picks the plan the owner means by it ("the pink house")
 *     "front": "south",                the side people look at (the plans here all face south, +z)
 *     "stages": ["the floor", ...],    the parts, in the order she builds them, in plain words
 *     "palette": ["minecraft:cherry_planks", "minecraft:cherry_stairs[facing=north,half=bottom]", ...],
 *     "blocks": [[x, y, z, palette index, stage index], ...] }
 *
 * y 0 is the first layer on the ground. Blocks are written the way the game's own commands write them.
 */
public final class Plan {
	/** One block of the plan: where (in the plan's own numbers), what, and which stage it belongs to. */
	public record Piece(BlockPos at, BlockState state, int stage) {}

	/** How big a plan can be: buildings are copied at their real size, palaces too (320 blocks each way, a million blocks). */
	public static final int MAX_SIDE = 320, MAX_BLOCKS = 1_000_000;

	public static final List<String> SHIPPED = List.of("cherry_house");

	/**
	 * What a building looks like, in words: how the owner can ask for it any way they like ("the pink house", "girl house"), and
	 * the words that get this one for sure ("a pink house"; {@code say}: no other building has the same ones).
	 */
	public record About(String name, String title, String description, String say) {}

	/** The small wooden house she builds without a plan (she gets the wood herself): one of the buildings to pick from too. */
	public static final About SMALL = new About("small", "a small wooden house", "A small plain wooden hut she makes from the trees"
		+ " nearby: one room, 5 by 5 blocks, walls three high with log corners, two little windows, a flat wooden roof and one door."
		+ " She chops the wood and crafts the planks and the door herself, so it needs nothing from anyone.", "a little hut");

	/** Descriptions longer than this are cut where she is told about them (the AI reads them with every ask). */
	static final int TOLD = 600;

	public final String name;
	public final String title;
	public final String description;
	public final int sizeX, sizeY, sizeZ;
	public final BlockPos door;
	public final List<String> stages;
	public final List<Piece> pieces;

	private Plan(String name, String title, String description, int sizeX, int sizeY, int sizeZ, BlockPos door, List<String> stages, List<Piece> pieces) {
		this.name = name;
		this.title = title;
		this.description = description;
		this.sizeX = sizeX;
		this.sizeY = sizeY;
		this.sizeZ = sizeZ;
		this.door = door;
		this.stages = List.copyOf(stages);
		this.pieces = List.copyOf(pieces);
	}

	/** "Cherry House" -> "cherry_house"; anything that isn't a plain name -> "". */
	public static String clean(String name) {
		String n = name == null ? "" : name.trim().toLowerCase().replace(' ', '_').replace('-', '_');
		return n.matches("[a-z0-9_]{1,40}") ? n : "";
	}

	/** The plans she can build: the ones that come with the mod and the ones in the folder. */
	public static List<String> names(@Nullable Path folder) {
		TreeSet<String> all = new TreeSet<>(SHIPPED);
		if (folder != null && Files.isDirectory(folder)) {
			try (var files = Files.list(folder)) {
				files.forEach(f -> {
					String n = f.getFileName().toString();
					String base = n.endsWith(".json") ? n.substring(0, n.length() - 5) : "";
					if (!base.isEmpty() && clean(base).equals(base)) all.add(base);   // (only names it can load back: lower case, no spaces or dashes)
				});
			} catch (Exception ignored) {
			}
		}
		return new ArrayList<>(all);
	}

	public static boolean exists(String name, @Nullable Path folder) {
		String n = clean(name);
		if (n.isEmpty()) return false;
		if (folder != null && Files.isRegularFile(folder.resolve(n + ".json"))) return true;
		return Plan.class.getResource("/data/opennpc/plans/" + n + ".json") != null;
	}

	/** Reads a plan by name. Throws with a plain reason when there is no such plan or it can't be read. */
	public static Plan load(String name, HolderLookup<Block> blocks, @Nullable Path folder) throws Exception {
		String n = clean(name);
		if (n.isEmpty()) throw new IllegalArgumentException("no plan named " + name);
		String text;
		Path own = folder == null ? null : folder.resolve(n + ".json");
		if (own != null && Files.isRegularFile(own)) text = Files.readString(own, StandardCharsets.UTF_8);
		else {
			try (InputStream in = Plan.class.getResourceAsStream("/data/opennpc/plans/" + n + ".json")) {
				if (in == null) throw new IllegalArgumentException("no plan named " + n);
				text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			}
		}
		JsonObject j = JsonParser.parseString(text).getAsJsonObject();
		List<BlockState> palette = new ArrayList<>();
		for (JsonElement e : j.getAsJsonArray("palette")) palette.add(BlockStateParser.parseForBlock(blocks, e.getAsString(), false).blockState());
		List<String> stages = new ArrayList<>();
		if (j.has("stages")) for (JsonElement e : j.getAsJsonArray("stages")) stages.add(e.getAsString());
		if (stages.isEmpty()) stages.add("the building");
		List<Piece> pieces = new ArrayList<>();
		int mx = 0, my = 0, mz = 0;
		for (JsonElement e : j.getAsJsonArray("blocks")) {
			JsonArray b = e.getAsJsonArray();
			int x = b.get(0).getAsInt(), y = b.get(1).getAsInt(), z = b.get(2).getAsInt();
			if (x < 0 || y < 0 || z < 0 || x > MAX_SIDE - 1 || y > MAX_SIDE - 1 || z > MAX_SIDE - 1) throw new IllegalArgumentException("a block is outside the plan (0 to " + (MAX_SIDE - 1) + " each way)");
			int stage = b.size() > 4 ? Math.max(0, Math.min(stages.size() - 1, b.get(4).getAsInt())) : 0;
			pieces.add(new Piece(new BlockPos(x, y, z), palette.get(b.get(3).getAsInt()), stage));
			mx = Math.max(mx, x); my = Math.max(my, y); mz = Math.max(mz, z);
		}
		if (pieces.isEmpty()) throw new IllegalArgumentException("the plan has no blocks");
		if (pieces.size() > MAX_BLOCKS) throw new IllegalArgumentException("the plan is too big (" + MAX_BLOCKS + " blocks at most)");
		BlockPos door = new BlockPos(mx / 2, 1, mz);
		try {   // (not needed: one written wrong is left out, never a reason the plan can't be built)
			if (j.has("door")) { JsonArray d = j.getAsJsonArray("door"); door = new BlockPos(d.get(0).getAsInt(), d.get(1).getAsInt(), d.get(2).getAsInt()); }
		} catch (Exception ignored) {
		}
		About about = about(n, j);
		return new Plan(n, about.title(), about.description(), mx + 1, my + 1, mz + 1, door, stages, pieces);
	}

	// ---------------------------------------------------------------- which building the owner means

	private static final Map<String, About> SHIPPED_ABOUT = new ConcurrentHashMap<>();
	private static final Map<Path, Object[]> OWN_ABOUT = new ConcurrentHashMap<>();   // (a file of the owner's: {when it changed, About})

	/** Every building she can build, with how it looks: the small wooden house, the plans that come with the mod, the owner's own. */
	public static List<About> all(@Nullable Path folder) {
		List<About> l = new ArrayList<>();
		l.add(SMALL);
		for (String n : names(folder)) {
			if (n.equals(SMALL.name())) continue;   // (that name is always the small wooden house)
			About a = about(n, folder);
			if (a != null) l.add(a);
		}
		return l;
	}

	/** A plan's title and description, without reading its blocks (kept until its file changes); null when it can't be read. */
	public static @Nullable About about(String name, @Nullable Path folder) {
		String n = clean(name);
		if (n.isEmpty()) return null;
		if (n.equals(SMALL.name())) return SMALL;
		try {
			Path own = folder == null ? null : folder.resolve(n + ".json");
			if (own != null && Files.isRegularFile(own)) {
				long changed = Files.getLastModifiedTime(own).toMillis();
				Object[] kept = OWN_ABOUT.get(own);
				if (kept != null && (long) kept[0] == changed) return (About) kept[1];
				About a = about(n, JsonParser.parseString(Files.readString(own, StandardCharsets.UTF_8)).getAsJsonObject());
				OWN_ABOUT.put(own, new Object[] {changed, a});
				return a;
			}
			About kept = SHIPPED_ABOUT.get(n);
			if (kept != null) return kept;
			try (InputStream in = Plan.class.getResourceAsStream("/data/opennpc/plans/" + n + ".json")) {
				if (in == null) return null;
				About a = about(n, JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
				SHIPPED_ABOUT.put(n, a);
				return a;
			}
		} catch (Exception e) {
			return null;
		}
	}

	private static About about(String n, JsonObject j) {
		String title = word(j, "title");
		if (title.isEmpty()) title = "a house";
		String d = word(j, "description"), say = word(j, "say");
		return new About(n, title, d.isEmpty() ? title : d, say.isEmpty() ? title : say);   // (a plan without them is known by its title)
	}

	private static String word(JsonObject j, String k) {
		try { return j.has(k) && j.get(k).isJsonPrimitive() ? j.get(k).getAsString().trim().replaceAll("\\s+", " ") : ""; } catch (Exception e) { return ""; }
	}

	/** The buildings for the AI, each with its words and how it looks: "cherry_house ("a pink house"): A cute pink cottage ...; small ...". */
	public static String choices(@Nullable Path folder) {
		List<String> l = new ArrayList<>();
		for (About a : all(folder)) {
			String d = a.description();
			if (d.length() > TOLD) {
				int cut = d.lastIndexOf(' ', TOLD);   // (at a word's end; a description with no spaces, as in some languages, is cut where it is)
				d = d.substring(0, cut > TOLD / 2 ? cut : TOLD) + " ...";
			}
			l.add(a.name() + " (\"" + a.say() + "\"): " + d);
		}
		return String.join("; ", l);
	}

	/** Words that say nothing about which building: what is left of "build me the pink house" is "pink". */
	static final Set<String> FILLER = Set.of("a", "an", "the", "me", "my", "us", "our", "you", "your", "i", "we", "build", "make", "do",
		"go", "let", "lets", "please", "can", "could", "would", "just", "now", "again", "new", "one", "ones", "that", "this", "it", "its",
		"some", "like", "of", "with", "and", "or", "for", "to", "in", "on", "at", "s", "plan", "house", "houses", "home", "building",
		"place", "thing", "structure", "auto", "any", "anything", "usual", "default", "whatever");

	/** True when the words say which building ("pink house"), false when they only ask for one ("a house", "", "auto"). */
	public static boolean specific(String said) {
		return words(said).stream().anyMatch(w -> !FILLER.contains(w));
	}

	/**
	 * Which building the owner means, from loose words ("the pink house", "girl house", "the little wooden one"): the plan's own
	 * name when it is one; else the one whose own words ({@code say}) were all said (of two, the one with more of them); else the
	 * one whose name, title, words and description share the most with what was said (a word that is the same counts more than
	 * one that only starts the same, "girl" and "girly"). "" when the words point at none, or at two just as much.
	 */
	public static String pick(String said, @Nullable Path folder) {
		List<About> all = all(folder);
		String exact = clean(said);
		for (About a : all) if (a.name().equals(exact)) return a.name();
		if (exists(exact, folder)) return exact;   // (a plan of the owner's that can't be read: asked by its name, she says what is wrong with it)
		if (exact.equals("small_house") || exact.equals("wooden") || exact.equals("small_wooden_house")) return SMALL.name();
		List<String> want = new ArrayList<>(words(said));
		want.removeIf(FILLER::contains);
		if (want.isEmpty()) return "";
		// (its own words, all said: "build me a pink house" is the cherry house for sure, whatever else shares a word)
		String called = "";
		int most = 0;
		boolean same = false;
		for (About a : all) {
			List<String> own = new ArrayList<>(new TreeSet<>(words(a.say())));
			own.removeIf(FILLER::contains);
			if (own.isEmpty() || !own.stream().allMatch(o -> want.stream().anyMatch(w -> w.equals(o) || alike(w, o)))) continue;
			if (own.size() > most) { most = own.size(); called = a.name(); same = false; }
			else if (own.size() == most) same = true;
		}
		if (!called.isEmpty() && !same) return called;
		String best = "";
		int top = 0;
		boolean tie = false;
		for (About a : all) {
			List<String> has = words(a.name().replace('_', ' ') + " " + a.title() + " " + a.say() + " " + a.description());
			int score = 0;
			for (String w : new TreeSet<>(want)) {
				if (has.contains(w)) score += 2;
				else if (has.stream().anyMatch(x -> alike(w, x))) score += 1;
			}
			if (score > top) { top = score; best = a.name(); tie = false; }
			else if (score == top && score > 0) tie = true;
		}
		return tie ? "" : best;
	}

	/** "girl" and "girly", "pinks" and "pink": one starts the other and both are four letters or more. */
	static boolean alike(String a, String b) {
		return a.length() >= 4 && b.length() >= 4 && (a.startsWith(b) || b.startsWith(a));
	}

	static List<String> words(String s) {
		List<String> l = new ArrayList<>();
		if (s == null) return l;
		for (String w : s.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) if (!w.isEmpty()) l.add(w);
		return l;
	}
}
