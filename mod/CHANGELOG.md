# Changelog

Each release of the mod, newest first. A release is built and tested for every Minecraft version in `versions.json`; the jar's
name says which one it is for (`open-npc-<version>+mc<minecraft>.jar`).

## 0.3.7

- **You pick where a building goes.** It always goes right where you are looking, 4 to 12 blocks ahead of you, with the front
  facing you. Keep looking at the spot until she starts. She no longer moves a building off to your side or behind you. If it
  can't go there, she builds nothing and is told what is in the way (water, cobblestone, a spot that is too uneven), so she
  can tell you to look somewhere else. The small wooden house follows the same rule. Buildings turn in quarter turns, so if
  you look at a slant the front faces you as nearly as it can.
- **She builds on ground that isn't level.** She digs the bumps away and fills the dips under the floor before she starts.
- **She remembers what she left unfinished.** Stop a building, do something else, and tell her to "carry on": she goes back to
  the same spot and picks up where she left off. This also works after she dies, goes through a portal, or you close the game
  and open it again. You need to be within 64 blocks of it; farther away, she says where it is. She keeps up to 8 unfinished
  buildings. Asking for the same building again near an unfinished one finishes that one first.
- **She keeps building when you walk off.** The land around her keeps running while she works on a building from a plan.
- **Words that always get the right building.** A plan takes a `say` line ("the grey stone tower"): say those words, in any
  sentence, and she builds that one.
- **Bigger plans.** Your own plans can be up to 320 blocks a side and a million blocks. Very big ones are new and have been
  tested less.

## 0.3.6

- **She builds whole buildings from a plan.** "Build me a house" now builds a pink two-floor cherry house, block by block:
  904 blocks in about ten minutes, with a stepped roof, a balcony, a porch, flower boxes and lanterns. She picks a level spot
  in front of you with the front facing you, goes part by part and layer by layer, walks to within reach of each block, and
  goes up on a little dirt pillar for what she can't reach (and takes it down after). The blocks are free while you are in
  creative mode. In survival "build a house" builds the small wooden house unless a plan is named (or the `house` setting
  names one); then the plan's blocks come out of her bag. Your own
  plans go in `config/opennpc/plans`. New settings: `house` and `freeBlocks`.
- **Ask for a building any way you like.** Every plan has a description of how it looks, and the AI is told each one, so "build
  the pink house" or "the girly one" builds the cherry house and "a little wooden hut" the small house. Words that fit no
  building get a reply with the ones there are. Your own plans take a `description` too.
- **A building from a plan goes on while you talk to her.** Only telling her to stop (or `/opennpc stop`), or giving her another job, ends
  it: "follow", "come" and "stay" don't. Told to build again after a stop, she carries on with the same building where she left off.
- **She knows how far along she is.** The AI is told the part she is on and the count ("working on the roof, 640 of 904 blocks
  placed, 70% done"), and an app that takes game events gets the same as she goes (`goal_progress`).
- **"Follow" no longer ends a job you gave her.** Following is what she does anyway when she has nothing to do.

## 0.3.5

- **She tells a voice app what happens in the game, as it happens.** During a call, an app that takes game events gets a key at
  the wait door, and she sends it what a friend playing along would notice: deaths and revives, health getting low, a fight
  starting and ending, monsters going after you or her, a bad fall, your hits on her, new places, rare loot, advancements, a
  minute idle, a thunderstorm. No call or no key: nothing goes out. The app's settings for how much she does on her own reach
  her too; with none, she does what she always did.
- **She only warns about monsters she would really fight.** Before, she counted every monster within 16 blocks of her, even one
  behind a wall, one far from you, or a creeper she never fights. The AI then asked her to attack, and she found nothing to
  fight. Now she reports only the monsters near you that she can see and would take on.

## 0.3.4

- **No more bursts of speed when she runs to catch up.** When she fell well behind, the game's own sprinting added 30% to her
  run all in one tick, and she shot ahead at up to 12 blocks a second, twice as fast as you can run. Now she runs at the speed
  she's meant to and still looks like she's sprinting. Her fastest is about 7 blocks a second.
- **She still keeps up when you sprint.** When you run, she runs a little faster than you (about 6.5 blocks a second to your 5.6).

## 0.3.3

- **Minecraft 26.3.** Open NPC is built and tested for Minecraft 26.3 (with Fabric API 0.166.2+26.3) as well as 26.1.2, from
  the same code.
- **Handing things over when you're up a rise works every time.** When she can't get closer to you, she now comes over to a spot
  right next to you. Before, about half the time that spot was past the edge of the rise, back at the bottom, and she never
  handed anything over.

## 0.3.2

- **She doesn't walk into holes to reach a tree.** Before walking to a block she checks that her way there really gets there; a
  way that only goes part of the way and ends well below the spot (into a crevice, say) is not taken, and she tries the other
  sides first. A tree she can't walk to is skipped as a whole, and she goes to the next one instead of trying its logs one by one.
- **She gets herself unstuck.** If she can't walk to a single tree from where she is (down a hole, say), she comes back to you
  and looks again from there. And when she can't get closer to you to hand something over (you're up a rise), she comes over to you.

## 0.3.1

- **A voice app can name her.** An app with the wait door can say her name, and she takes it in the game and in her instructions,
  changing it the moment you pick another companion there. The new setting `useAppName` (on to start) allows it; `/opennpc name`
  turns it off so a name you give her stays. Names can use any language's letters now.

## 0.3.0

The first release. She is early: try her in a world you don't mind her changing.

- **A companion in any world**, single-player included: her own look, a name you choose (Ana to start), follows you at a friendly
  distance, comes when called, stays when told, comes back if she's lost or knocked out, and follows you through portals.
- **Your own AI**: any address that speaks the OpenAI-style chat completions API with tools (OpenAI, OpenRouter, or a model on
  your own PC). She asks it when you type to her, when a job ends and when she has free time. A voice app on your PC can talk to
  her through the wait door.
- **Jobs**: chops real trees and hands you the logs, mines stone, coal, iron, gold and diamonds she can see, crafts anything with
  a crafting recipe (setting down her own table and packing it up after), fights monsters near you, picks things up and hands them
  over.
- **Building**: a small wooden house near you with a door, two windows and a flat roof, from wood she gets herself.
- **Farming**: makes a hoe, plants a field near water, harvests it and sows it again.
- Not yet: smelting (so iron tools come from you), torches, glass windows, other house shapes.
