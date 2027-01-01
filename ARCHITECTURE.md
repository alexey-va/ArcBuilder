# ArcBuilder architecture

Use this file as the starting map for structural work. It describes the
standalone Paper plugin, its command flow, safety boundaries, persistence, and
the files that normally change when a builder operation is added.

## Repository boundary

ArcBuilder owns survival-friendly building tools and construction books.
It consumes published `arc-core` modules for lifecycle, scheduling, text,
player-state snapshots, SQL, logging and health reporting. Only expiry reads
the proxy history through the existing `ARC` plugin's public
`PlayerTelemetryModule.storeOrNull()`. The accessor and telemetry DTOs are
compile-only and stay with their provider. A missing provider pauses expiry.

- Paper entry point: `src/main/kotlin/ru/ruscrafting/builder/paper/ArcBuilderPlugin.kt`
- Builder module binding: `src/main/kotlin/ru/arc/buildertools/BuilderToolsModule.kt`
- Runtime orchestration: `src/main/kotlin/ru/arc/buildertools/BuilderToolsRuntime.kt`
- Command and permission declarations: `src/main/resources/plugin.yml`
- Builder policy, limits, and player text: `src/main/resources/modules/builder-tools.yml`
- Book presentation and behavior: `src/main/resources/modules/auto-build.yml`
- Reviewed legacy/system book catalogue: `src/main/resources/modules/system-build-books.yml`

`ArcBuilderPlugin` installs the Paper runtime and optional hooks,
initializes `BuilderToolsModule`, publishes health, and closes those owners in
reverse order. Startup fails closed if a required runtime invariant is not met.

## Command path

`BuilderToolsModule` binds `/builder`, owns `admin`, local-console-only `debug`
and `reload` even while tools are disabled, and delegates gameplay to one
`BuilderToolsRuntime`. Root literals live in `BuilderRootCommand` inside
`BuilderToolsExperience.kt`; tab completion and dispatch live in
`BuilderToolsRuntime`.

| Command | Planner or owner | Plan kind | Permission |
| --- | --- | --- | --- |
| `wand`, `clear` | `BuilderSelectionController` plus the runtime | none | any builder permission |
| `rotate` | `BuilderHandTools` and `BuilderBlockRotation` | `ROTATE` | `arcbuild.rotate` |
| `buildwand` | `BuilderHandTools` and `BuilderLayerShape` | `BUILDWAND` | `arcbuild.buildwand` |
| `fill` | `BuilderFillController` | `FILL` | `arcbuild.fill` |
| `replace <old> <new> [confirm]` | `BuilderReplaceController` | `REPLACE` | `arcbuild.replace` |
| `disconnect [confirm]` | `BuilderFenceConnectionController` | `FENCE_DISCONNECT` | `arcbuild.disconnect` |
| `copy`, `paste` | `BuilderClipboardController` | `PASTE` for paste | `arcbuild.copy`, `arcbuild.paste` |
| `move` | `BuilderMoveController` | `MOVE` | both `arcbuild.copy` and `arcbuild.paste` |
| `deconstruct` | `BuilderDeconstructionController` | `DECONSTRUCT` | `arcbuild.deconstruct` |
| `crown` | `BuilderCrownController` | `CROWN` | `arcbuild.crown` |
| `display` | `display/BuilderDisplayEditor` | separate decorative entity edits | explicit `arcbuild.display` |
| `assist [on\|off]` | `BuilderPlacementAssist` | native single-block placement | personal preference; no builder permission |
| `book` | `BuilderBookLifecycle` and its coordinators | `BUILD_BOOK` when building | book permissions |
| `confirm`, `cancel`, `undo`, `status` | `BuilderToolsRuntime` | `UNDO` for undo | existing operation context |

`BuilderPermissionPolicy.kt` is the canonical mapping between features and
permissions. `arcbuild.use` is the umbrella permission; size and hourly tiers
are resolved there as well.

The display editor deliberately sits outside the umbrella permission. Its
permanent decorative entities are native Paper Displays with editor and owner
PDC markers; it never adopts foreign plugin displays. `arcbuild.display.admin`
only overrides ownership of editor-created objects and still requires
`arcbuild.display` and ordinary build access. The runtime supplies the existing
loaded-chunk, range, world border, game-mode, world and Lands protection checks.
The controller owns entity picking, editing sessions, provisional private
previews and their cleanup; runtime shutdown closes it, preserving committed
decorations. The runtime tick drives it alongside the existing selection panel.
Active editor input suppresses the ordinary selector and crown brush paths.
There is no building-material transaction or inventory redemption: zero-cost
decoration is assessed in `docs/display-editor-economy-20261021.md`.

`BuilderPlanningHost` is the shared runtime preflight and plan boundary for
the fill, replace, fence-disconnect, and move controllers.

`/builder move` previews a one-block shift along the dominant look axis, including
up and down. The selection-panel action first arms direction picking; a fresh
main-hand selector click chooses the look direction, then opens the same explicit
plan confirmation. Same-tick and offhand clicks do not choose a direction. The
runtime clears that transient mode on cancel, another action, tool/context exit,
disconnect, or shutdown. World capture uses the shared sliced planning queue.
`BuilderMoveController` combines source removal and placement from one snapshot,
so overlapping source and destination have one final change per position. Unsafe
blocks remain excluded. Safe occupied destinations outside the movable snapshot
are captured through `BuilderDeconstructionController.captureBlocks`, using the
same deconstruct permission, protection, native drops without Silk Touch, pooled
tools and inventory-capacity rules. Replaceable plants yield no drops or wear;
unsafe destinations still reject the whole move. Source overlap never yields
deconstruction drops. Optional `BuilderMoveDeconstruction` journal metadata records
the exact occupied target positions and tool-free bypass use; after removing those
preimages, domain validation still requires exact source block-state conservation.
An occupied target with the same final state stays in the changes, so confirmation,
rollback and undo retain its preimage and protection check. Undo consumes the frozen
target drops before restoring the world; successful tool wear stays spent, as in
deconstruct. Older journal records have no metadata and retain inventory-free MOVE
validation. MOVE does not emit construction rewards.
The existing captured multi-block policy excludes unmatched door/plant halves;
only complete safe pairs are moved, without synthesizing their companions.
The runtime shifts selection corners only after that MOVE reaches COMMITTED and
only while the original selection is still current; preview, cancellation and
rollback preserve the corners. This follow state is transient; journal recovery
continues to use the ordinary durable block preimages.

## Hand tools

The selector, wrench and layer wand have distinct persistent item keys. Only
a blaze rod with the previous BuildersWand string ID `1` is accepted as a
legacy layer wand. Both direct tools require the live main hand and feature
permission and leave pending selection or book plans alone.

The wand explores side neighbours in the plane of the clicked face, preferring
nearby cells. A rejected cell cannot connect two regions. The compact private
display frame holds a merged grid, gold depth guides and material samples.
Only an admitted frame which still matches the click can become a plan.
A direct click confirms at most nine cells. The runtime validates each exact
preimage before locking, then uses the normal durable operation, including
inventory checks, history, rollback and physics. The persisted layer origin
allows a last support check at each write. Wrench operations never exchange
inventory, grant damage immunity or restore inventory on crash recovery.
Shift-left-click is restricted to undoing a layer and uses the same inverse
as the normal undo command.

## Personal placement assistant

`BuilderPlacementAssist` owns persistent opt-in plus a transient geometric
constraint. The normal public flow is `assist on|off`; all players can choose
it without builder permissions. Clickable state messages expose the same actions;
the bundled help also links to enabling it, without replacing existing help lists.
The existing selection panel adds one current-state toggle to
its ordinary action pages, preserving pending-plan and operation controls.
Enabled players default to AUTO through the
versioned mode key, including players who selected an older manual mode.
Explicit `line`, `plane` and `reset` remain compatibility commands. Ordinary
world, recovery, lease, game-mode and operation-lock gates remain authoritative;
display editing and paste placement own input while their sessions are active.

AUTO learns the support plane from an ordinary placement and the cardinal row
from two adjacent successful placements. The next row cell is `last + direction`
only when the actual eye ray intersects that cell before a nearer obstacle.
Otherwise AUTO considers exactly the first cell where that ray enters the
fixed one-block-thick floor/wall layer. It never substitutes a nearby supported
cell. No support disengages assistance; a supported protected or colliding cell
keeps its blocked guidance and consumes the engaged input without native
placement. In AUTO an existing cell directly hit by the ordinary ray restores
vanilla placement, allowing a new layer to establish its anchor. An already
claimed air offer that becomes occupied remains rejected without fallback.
Interactive or custom blocks retain ordinary input.
A fresh ordinary placement outside the constraint starts a new anchor. Looking
away or sneaking alone does not select a new mode or require a reset command.

The shared resolver supplies both the shown cell and immutable input offer.
`USE_ITEM` and matching `PLAYER_BLOCK_PLACEMENT` inputs claim at most one offer
atomically; main-thread revalidation checks connection, lock, world, item, slot,
current/input aim and target. At most one native attempt is admitted per player
per runtime tick. The Paper 1.21.11 and 26.3 native adapter remains the sole block
and item mutation path. Cancelled sequences are acknowledged on the captured
connection; redirected use-on inputs also receive authoritative original
clicked/adjacent block and inventory correction. Close/reset drains pending
corrections without placing blocks. No inferred mouse-hold timer places blocks.

The row progression and exact ray criterion follow
[Pro Placer 1.21.11, commit cc3bfe5](https://github.com/Fuzss/pro-placer/blob/cc3bfe5680d1200f41600b6d5ea1213b7b4add0b/Common/src/main/java/fuzs/proplacer/client/handler/AbstractFastBlockHandler.java).
AUTO plane extension is ArcBuilder behavior. The original client mod observes
key release and invokes native interaction every active client tick; a
server-only implementation cannot reproduce those unavailable client signals.

## Selection and preview

The held selector resolves its cursor every tick through `BuilderSelectionTarget`.
Ordinary aim selects the ray-hit block; sneaking selects an adjacent air cell on
the hit face, or an air cell five blocks along the eye ray when nothing is hit.
The bounded ray is checked for loaded chunks before Paper traces precise collision
shapes, and target height, border and chunk checks precede air reads. Both mouse
buttons, including air clicks, use this same resolver after private action-panel
controls have first refusal. Repeating the same corner is a no-op.
An independent private `TARGET` layer in `BuilderBlockDisplayRenderer` draws a
white twelve-edge cell outline. It reuses selection bounds and packet lifecycle;
moving targets retain their logical part IDs. Tool/context exits clear that layer without
discarding saved selection corners. The existing one-tick panel task owns cursor
refresh, including aim, movement and sneak changes.
The renderer combines selection, plan and book layers into one desired set per
viewer, including only permitted scenes in the current world. The twelve-edge
cursor has a separate logical attachment on the same captured channel and shared
packet budget, so aim changes never copy or reconcile large static previews. Compact cursor
frames admit all their changed parts in one budget transaction; a deferred frame
retains its complete previous pose and retries only the latest desired pose.
Removing either stream preserves the other; book observers never receive the
owner's private selection or cursor. Chunk eviction, replay, disconnect and close
drain both streams through the existing packet lifecycle.

`BuilderSelectionController` owns two in-memory corners per player. The selector
wand is recognized by persistent item data in `BuilderToolsRuntime`. A complete
selection becomes the immutable `BuilderSelection` domain value from
`BuilderToolsDomain.kt`, which provides bounded top-down and bottom-up position
iteration.

`BuilderWorldEditSelection` adds the same private cursor and cuboid outline to an
active WorldEdit/FAWE selection wand. Ordinary clicks remain native; Shift-left
and Shift-right select the resolver's air cell as native WE point 1 and 2. The
LOW interaction listener denies the item before WE's NORMAL listener, avoiding
two selections. The adapter uses the existing session's actual tool binding,
tool permission, selector and actor limits; it never grants editing permissions
or changes world blocks. Preview reads never create sessions or reset a selection
from another world. A first Shift-click can initialize the native session only
for the configured default wand with the native selection permission, after
which the actual loaded tool binding is checked. Non-cuboid selectors retain their native point semantics
without a misleading cuboid outline. A lone primary point is rendered while a
cuboid is incomplete; its full pair appears once both points exist.

While that wand is held, the shared selection layer shows WE points; switching
away restores the independent ArcBuilder corners. WE commands such as `//pos1`,
`//expand` and `//sel` are reflected by the existing per-tick refresh. ArcBuilder
selection actions and axis controls still require its own selector. Book, paste
and display-editor input retain ownership. This optional adapter adds no command,
permission, config setting or separate renderer, and does not apply ArcBuilder's
building-world or size restrictions to the native WE selection.

The runtime validates axis and scan-volume limits before a planner sees the
selection. `BuilderBlockDisplayRenderer` and `BuilderPreviewSessions` render
player-only selection and plan displays; preview rendering never mutates the
world. `BuilderPreviewPacketTransport` uses the installed PacketEvents 2.12.1
to send client-only BlockDisplay entities instead of registering Bukkit entities.
The renderer reads Bukkit state and converts block states on the server thread;
immutable spawn/metadata/destroy batches are encoded and flushed on each captured
connection's Netty event loop. Entity IDs come directly from Paper's global
`UnsafeValues.nextEntityId()` allocator; no reflection lookup or native spawn is needed. `BuilderPacketScene` retains unchanged entity IDs,
tracks the owner and permitted book-preview observers, and replays displays after
client chunk eviction, world changes, respawn, or reconnect. Cleanup uses the
same ordered connection queue. `BuilderBookPreviewPresentation` assembles its
two packet-text faces with Core's `PacketDisplayScene` and binds the single
native Interaction through `PaperSpatialControls`; book ownership, observer
permissions and placement menus remain in the Builder adapter.

Large preview windows select the nearest K blocks with a bounded heap and retain
schematic order. Both plan and book previews capture eye coordinates every
`preview.movement-period-ticks` (2 ticks by default). `BuilderAsyncPreviewWindow`
selects indices against copied coordinates off-thread, with one calculation in
flight and only the latest pending position. Every positional change qualifies;
there is no distance dead zone. Unchanged positions skip calculation, and an
unchanged selected set skips scene work. The runtime's shared `BuilderPlanningWork`
queue captures stable display keys and allocates new packet records within its
per-tick native budget; retained specifications and records are reused. Key diff
and retained-map assembly run on a worker. A replacement publishes only after
all records are ready, so large updates can span several ticks. World-surface
checks and book guidance keep their separate, slower cadence. Closing, replacing
or suspending a preview invalidates late calculations; lifecycle tokens also fence
reload and shutdown. Selection, clipboard, pending plan, and active operation are distinct
states and must not be collapsed into one session object.

A model replacement keeps the last scene visible until the new selection is
ready, then submits the complete desired scene to the connection. A failed initial
render clears that old scene so another plan cannot remain visible indefinitely.

Book previews omit a full opaque cube only when the selected display window
also has full opaque cubes on all six sides. Spaced or enlarged replacements
do not provide cover. The renderer keeps the omitted records available for
each viewer near or inside the model and at unsent chunk boundaries. Outlines
and construction plans are independent of this filter. Exposed cells keep
exact matches, then reuse a display at the same pose for a block-state change
or move an identical display within its existing chunk.

Each connection shares a budget of 160 book spawn and update packets per
Paper tick across revisions. Cleanup can run immediately. Newer revisions
replace unsent work and reconcile against displays already sent. The shared
Core limits still apply. Placement waits for the owner's current book scene.
The controls retain the last published pose while accumulating accepted
translations. They refresh after four quiet ticks in the menu or six on the
world panel (Core already filters duplicate gestures for 250 ms), with a
maximum wait of twelve ticks from the first move. Rotation, mirror and reset
supersede pending translations. `BuilderBookPreviewTrafficTest` decodes the
outgoing packets and checks the resulting house after each move and rotation.

The completed-selection chat surface exposes only operations that consume the
current selection. `copy` runs immediately because it only records a temporary
clipboard, while `disconnect` and `deconstruct` run only their preview-producing
forms. Commands that require material arguments (`fill` and `replace`) use
`suggest_command` with a trailing space so the player finishes the command;
the surface never clicks an immediate-confirm variant.

The native selection action panel appends `CROWN` after `DISCONNECT` on its
paginated action list. It opens a Paper dialog for shell thickness, the existing
crown density choices, and one searchable leaf material. The selection is
captured when the dialog opens and rechecked with the selector, permission, and
pending crown plan before planning. A rounded dilation covers one-block,
line, and cuboid selections, including replaceable air inside the selected
volume; occupied blocks are preserved. The expanded scan is bounded before
world reads. Preview and confirmation then use the ordinary `CROWN` plan
transaction, with one selected leaf per changed block in survival and no
material cost in creative. The legacy point-command and brush continue to use
their radius, noise, and palette settings.

## Plan and mutation transaction

All ordinary world changes use `BuilderPlan` and `BuilderBlockChange` from
`BuilderToolsDomain.kt`:

1. A feature controller captures the selection on the Paper primary thread in
   slices. It checks loaded chunks, feature permission and protection, then
   records exact canonical `beforeBlockData` and `afterBlockData`. Detached
   geometry, ordering, validation and material aggregation run asynchronously.
   Planning does not change the world.
2. `BuilderToolsRuntime.preparePlan` installs a timed preview. The player still
   owns all materials and the world remains untouched.
3. `/builder confirm` revalidates the plan, game mode, inventory snapshot,
   block states, range, loaded chunks, world border, and build protection.
4. The journal crosses `PREPARED` and `APPLYING` durability barriers before
   mutation. `BuilderOperationLocks` prevents conflicting player or chunk work.
5. Changes are applied in bounded per-tick batches with
   `Block.setBlockData(after, false)`. Each actual change is attributed to the
   saved player in CoreProtect. An unchanged overlap advances the plan cursor
   without a world write or history entry.
6. Rewards are delivered and the journal becomes `COMMITTED`. Any failure
   restores prior block data and player state or leaves an explicit recovery
   hold instead of guessing about an ambiguous outcome.
7. `/builder undo` builds a new inverse plan from a committed record; it uses
   the same preview, confirmation, protection, journal, and recovery path.

`BuilderToolsPaperSupport.kt` contains the local journal, exact item codec and
inventory exchange, block-safety policy, and placement-cost rules.
`BuilderPlayerRecoveryCoordinator` owns delayed player-state
recovery after disconnects or uncertain acknowledgement.

`BuilderPlanningWork` owns one shared Core `BudgetedTaskQueue` for the runtime. All native
planning and revalidation requests share a round-robin budget of at most 128
steps and approximately 2 ms per tick. The time limit is checked between native
calls; a single Bukkit call cannot be interrupted. A step captures one block or
one exact item prototype. Repeated item prototypes reuse the captured serialized
metadata rather than serializing it once per block. Confirmation, undo and
startup rollback use the same sliced boundary. When rollback needs a chunk,
`BudgetedTaskQueue.await` parks the step until the asynchronous load completes.
The resumed step checks that the chunk is loaded before touching blocks.
Request identity and current player, world, book, slot and selection state are
checked before applying a deferred result.

Gameplay never waits for storage completion on the server thread. Startup and
manual reload prepare configuration sequentially. Closing a runtime cancels
native continuations, finishes accepted writes on its storage executor, and
closes SQL before returning. Maintenance may block for this I/O; it never waits
for work scheduled on a future Paper tick. Local preview bindings close inline;
Core's detached packet cleanup remains asynchronous and owns only the captured
old handles and connections. Shutdown during an unfinished mutation retains its
durable preimage and an explicit recovery hold; startup reconciles it in slices
before refunding or acknowledging the operation.

## Committed neighbour physics

Ordinary plans write blocks without physics while inventory and journal rollback
are still possible. After the COMMITTED durability barrier, the runtime releases
the plan's world locks and runs one bounded pass (at most `blocks-per-tick`
positions per tick), retaining the player lease until it finishes. It never
rewrites a block that earlier physics or another actor has already changed.
Physics failures are logged and reported separately; a committed operation is
never rolled back after vanilla drops or neighbour changes may have happened.

`PaperBuilderPhysicsUpdater` binds the exact Paper 1.21.11
`Level.notifyAndUpdatePhysics` method. It uses UPDATE_NEIGHBORS (1), depth 512,
and the original/current block states. This performs both neighbour and shape
updates without a second block write or duplicate client packet. The binding is
validated before entering the mutation transaction. Reapplying identical data
with `setBlockData(..., true)` is a vanilla no-op and is not used as a refresh.
The adapter is version-bound; the real Paper E2E lamp/undo scenario verifies it.
The implementation contract is documented in [Paper 1.21.11 Level.java.patch](https://raw.githubusercontent.com/PaperMC/Paper/ver/1.21.11/paper-server/patches/sources/net/minecraft/world/level/Level.java.patch).

Fence-disconnection plans and their undo intentionally skip this pass. Durable
construction-book steps retain their separate durable lifecycle. Once the
completion record is finalized, their fences, walls and panes use the narrow
Arc Core connection-repair operation with exact expected-state comparison.
Vanilla physics
may change blocks beyond the selected region and continue on later ticks; undo
retains exact-state validation and refuses stale tracked states. This pass is
best-effort across server shutdown, not a persisted physics simulation or a
snapshot of all possible vanilla cascades.

## Safety and integrations

`BuilderBlockSafety` rejects unsafe technical state, tile entities, custom
ItemsAdder blocks, extended pistons, occupied beds, waterlogged
state, materials without a canonical construction item, every current
`*_ORE` material, and ancient debris. Treating reward-bearing ores as unsafe
also excludes them from clipboard capture and makes both ordinary-plan and
durable construction-book revalidation fail closed. Individual controllers add
operation-specific restrictions. Ordinary redstone components, lit and powered
states are allowed. The material gate detects tile entities from Paper's
`BlockData.createBlockState()` and caches the result, rather than rejecting
whole name families. Containers and other blocks with tile data remain outside
the lossless plain-item transaction.

`BuilderToolsRuntime.ensureMutable` is the shared boundary for range, loaded
chunks, world border, Lands build permission, and placement checks. Wilderness
is buildable. WorldGuard is deliberately not a dependency. CoreProtect is
required by the bundled policy unless the runtime override disables that gate
for a controlled test environment.

`BuilderCoreProtectBridge` captures the previous Bukkit `BlockState` before
mutation and reads the actual new state afterwards. It submits removal before
placement, skips air and identical states, and preserves changes to block data
such as orientation. Construction books capture both halves of a paired block
before writing either. They submit history after the atomic placement succeeds.
Undo, rollback and startup recovery use the saved player name. Native player
placement events stay with CoreProtect's own listeners.

With the required policy, a disabled API or a halted CE 25.0 consumer blocks
new work. A rejected write causes compensation. If only removal was accepted,
restoring the block submits only its placement. Restoring blocks and inventory
remains possible during an audit outage. Debug counters distinguish accepted
removals and placements from failures. CoreProtect owns asynchronous persistence,
so acceptance alone cannot guarantee a durable database row.

Lands, ItemsAdder, EconomyShopGUI, RedisEconomy/Vault and zAuctionHouse are
discovered in `ru.arc.hooks`. Feature code
must go through these boundaries rather than linking optional plugins directly
from domain values.

## Fence disconnection

`/builder disconnect` is intentionally a one-shot selection operation. The
plain command prepares a preview; `/builder disconnect confirm` applies the
same plan immediately. Both forms use the same preflight, revalidation,
journaling, mutation, CoreProtect, and undo pipeline.

The planner has deliberately narrow scope:

- only vanilla materials whose names end in `_FENCE` are considered;
- fence gates, walls, panes, custom blocks, and other `MultipleFacing` blocks
  are not changed;
- every currently connected `MultipleFacing` side is cleared in the planned
  block state;
- already disconnected fences are skipped;
- the operation has no item cost or reward and remains confirmed and undoable;
- a later neighbor update may reconnect a fence according to vanilla physics.

Do not add coordinate persistence or block-physics listeners to this command.
Persistent connection suppression would be a separate feature with a separate
lifecycle and data model.

## Deconstruction tools

Survival deconstruction scans the complete storage inventory for damageable
tools. The planner searches the held slot first and then all other storage slots
for a preferred tool for each block. It pools their durability, never spends the
final point on any tool, and snapshots every used slot into the journaled plan
so confirmation fails if an item moves or changes.

Drops use Paper's normal tool-aware drop query with Silk Touch removed from a
clone of the selected tool; all other item state, including Fortune, is kept.
The explicit `arcbuild.deconstruct.without-tool` permission permits bare-hand
fallback when there is no suitable remaining tool. It is deliberately not a
child of `arcbuild.use`, so operators must grant it separately. Because this
permission is declared in `plugin.yml`, adding it to a running server requires
the normal plugin restart path rather than `/builder reload`.

## Exact block replacement

`BuilderSelectionActionPanel` adapts the held-selector view to Core's
`PaperActionPanels`. Builder owns selection and plan identity, eligibility,
localized actions, paging and action dispatch; Core owns placement, packet text,
private Interaction targets, hover, deduplication and lifecycle cleanup. The
adapter includes both the domain context and the exact selection in every input
identity and rechecks them before dispatch to the existing runtime. Both mouse
buttons use Core's bounded actual-eye plane aiming rule. A compact two-column
panel shows six actions per page and arrow navigation with a separate page
caption. Reset selection is always on the first page, including with a clipboard
and every permission available. The owner menu uses
`FollowView(..., ActionPanelViewMotion.AIM_STABLE)` and
`ActionPanelDepth.VIEW_OVERLAY` both near and far from the selection. Native
see-through text/background keeps it visible through real and packet-preview
blocks; placement and input skip block occlusion while retaining full-panel reach,
owner/context/action authority, and actual-eye hit rectangles. Only a hit inside
a control is consumed before the selector's ordinary world action.

The plane translates with meaningful body motion (0.03 blocks) without capturing
the yaw used to aim at a side button. Head aim inside the menu and crouching keep
its pose; a large head turn latches a new direction and recentres by at most
12 degrees per tick. Reaching an enabled button with the actual eye ray or a
consumed click freezes that recenter. Page changes and
paste confirmation retain the current reachable plane rather than placing a new
one. Text keys remain stable; changing semantic context rotates native input IDs
so old gestures cannot confirm a replacement plan. Changing a selection corner
discards its pending ordinary plan. Tool, world, teleport, selection and runtime
lifecycle changes clear the controls. Geometry remains under `selection-panel`
in `builder-tools.yml` and is validated before reload activation.
`max-selection-distance` and `obstacle-max-shift` remain accepted compatibility
settings; the personal overlay no longer uses selection distance or block
avoidance to choose its placement.
With `selection-panel.suppress-selection-glow` enabled (the default), looking
toward the panel temporarily disables selection glow while retaining its frame.
The gaze area covers the full panel with hysteresis; looking away or closing the
panel restores glow. Changes use budgeted metadata updates on existing display
IDs. Reload replaces the panel settings, including this switch.
The adapter retains its owned packet-display runtime and closes it after Core
has released panel handles and targets. Double-sided book-preview and persistent
construction-site gateways use the same Core scene and spatial-control family;
their domain owners and authored project anchors remain in Builder.
The book action copies the current selection before draft creation. It snapshots
the chosen inventory book slot and revalidates that stack before durable delivery;
the command's existing main-hand source and journal recovery remain available.

`BuilderMaterialPicker` uses `PaperDialogRuntime` and its shared navigation.
Fill opens safe placement materials; replace collects safe source materials in
1024-block server-thread slices before opening source and target screens. Search
uses bundled Russian labels and English material IDs, explicit submission and
24 results in three columns per page. Case, spaces, underscores and the vanilla
namespace are normalized. Exact, whole-name prefix, word-prefix and substring matches precede
bounded typo matches; adjacent transposed letters count as one typo. Queries of
four to six characters allow one typo, longer queries allow two, and shorter
queries require a literal match. Shorter identifiers precede longer equal-rank
matches, then recent choices break equal relevance scores.
With no query, air comes first when supplied by the caller, followed by the six
most recently selected final materials and owned materials. Search never adds
materials outside the caller's safe candidate list.
Query edits are not streamed by vanilla Dialogs. `BuilderLocalePolicy` selects
`default-locale` unless `locale.follow-client` is enabled; the module runtime
factory applies and restores that policy through the existing reload transaction.
Callbacks revalidate the original selection, held selector and permissions.
All world edits still enter the existing planners, preview, confirmation and
durable operation transaction; the panel does not add a second mutation path.

`/builder replace <old> <new>` scans the current selection for one exact vanilla
material. The plain command prepares a preview; adding `confirm` as the final
argument applies the same plan immediately. Both paths use the ordinary
preflight, inventory, journal, CoreProtect, and undo transaction.

Material arguments in `replace` and `fill` accept both Bukkit names and Russian
camelCase names, for example `diamond_block` or `алмазныйБлок`. Matching ignores
case; Russian aliases also accept `е` for `ё` and underscore separators.
`BuilderMaterialArguments` owns parsing and completion names. Ambiguous Russian
names are omitted instead of silently choosing a material. Replace completion
uses the planner's coupled-block restriction and default-state safety checks;
legacy materials are excluded before querying modern Bukkit material metadata.
Russian names precede English identifiers in material completions. The runtime
also reorders the final `AsyncPlayerSendSuggestionsEvent` result because
Brigadier sorts Bukkit completions before packet delivery; it preserves the
existing suggestions, ranges, tooltips and permission filtering.

The bundled `materials/ru_ru.json` contains the `block.minecraft.<id>` labels from
Minecraft 1.21.11's official Russian asset (SHA-1
`6efaa4396b51eae6de896704c442cd8002b1a66c`, asset index
`951ed1deacbc1d616ba0378d8e110008249c3e40`). It requires no runtime download.

`BuilderReplaceController` copies only block-data properties supported by both
source and target through `BuilderCompatibleBlockState`. This preserves useful
state such as direction, rotation, stair half and shape, slab type, log axis,
fence faces, candle count, lantern suspension, snow cover, and walls without
copying unrelated state. Unsafe containers and custom blocks are skipped.
Coupled multi-block sources such as doors, beds, and tall bisected blocks are
skipped, while coupled targets are rejected, so the operation never creates or
replaces a single incomplete half.

In survival, every changed block consumes the target construction item and
returns the source construction item when present. `replace air stone` (or
`replace воздух камень`) fills all three vanilla air variants and returns no
source item. Explicit `cave_air` and `void_air` match only their exact variant.
The journal retains each original state for undo. Canonical `air` is also a
replacement target: it removes only the selected source material, costs no
target item, and retains replacement's canonical source-item refund. It does not
use deconstruction's native loot or tool-wear rules, nor emit placement progress.
Undo consumes that refund before restoring the exact original block state.
The source picker still lists only safe materials actually present in the
selection. Creative plans carry no item exchange.

## Clipboard and construction books

`BuilderClipboardController` copies only safe blocks, stores coordinates
relative to the selected cuboid and the player's anchor, rotates cloned block
data, and plans paste from an explicit immutable anchor and rotation.
`BuilderPastePreview` owns the separate MOVING, PLANNING and FIXED input states.
The moving anchor uses `BuilderSelectionTarget`, including Shift adjacent/free-air
targeting. Initial facing plus explicit left/right rotation chooses orientation;
aiming alone does not rotate the clipboard. The private PASTE layer reuses the
async nearest-block window and shared native capture budget, with relative
geometry prepared off-thread once per rotation. Only the bounded displayed
window is translated on target changes. Its origin callback identifies the
last complete published scene; a fresh main-hand click locks exactly that
anchor and rotation before one full protected/material-aware paste plan.
Moving input suppresses selection corners, crown brush and native placement
assistance. The launch gesture cannot lock the scene in the same tick. Context
exits and cancellation fence deferred work and clear only that paste session;
the clipboard remains available until its ordinary TTL. After fixation, the
existing plan, repricing and explicit confirmation transaction remains authoritative.

The book subsystem is larger and should be entered through
`BuilderBookLifecycle.kt`:

- `BuilderDraftLifecycle` and `BuilderDraftJournal` own free draft creation and
  crash recovery;
- `PlayerBuildBookStore` owns player schematic persistence;
- `BuilderBookSqlRegistry` is the authoritative MySQL registry for blueprints,
  instances, minting, ownership generation, and one-time use;
- claim, mint, release, pricing, wallet, auction, and status behavior is split
  into the correspondingly named coordinators;
- `BuildingManager` and `ConstructionSite` own interactive book previews and
  transforms.

The book SQL lifecycle acquires its shared lease and binds its coordinators
synchronously during startup. Migrations remain asynchronous and readiness
remains false until they finish. Native callbacks are sealed before the storage
FIFO closes the registry and SQL lease; maintenance waits for that I/O-only
terminal work before opening replacement journals. A failed close stops reload.
Pool settings and financial behavior are unchanged.

The auction adapter distinguishes a missing live-cache entry from a positively
read native `DELETED` item carrying the exact instance and lease token. A native
expiry event is only a trigger for that durable lookup: it precedes zAuctionHouse's
storage update and can race a successful claim. Confirmed native closure changes
only `LISTED` to `AUCTION_CLOSED`, retaining the reservation, owner, generation and
mint history. This state proves neither destruction nor delivery and creates no
book, transfer or refund. Startup no longer reports it as an unexplained missing
listing. One exact physical token can still finish the existing ownership transfer
from either state; ordinary building, copying and selling still require
`AVAILABLE`.

`AUCTION_CLOSED` uses the existing status column and needs no schema migration,
but older ArcBuilder binaries cannot parse this enum value. Upgrade every backend
sharing the book registry before recording it. Before an authorized rollback to
older code, convert only `AUCTION_CLOSED` rows back to `LISTED` while retaining every
reservation and identity field; stop newer writers first so they cannot recreate
the value during rollback. This restores the older fail-closed recovery behavior
without releasing or reissuing a book.

Confirmed build books do not use the ordinary all-at-once mutation path.
`BuilderConstructionProject.kt` owns a durable, restart-safe project that
advances one exact step at a time. A validated door, bed, or other true
two-block pair is ordered by its item-owning primary half and both halves are
written in the same server tick after both positions pass the live safety
check; the durable companion step then reconciles the already-applied block.
Only the physical book is consumed at startup. Each step obtains its own
material later, applies its prevalidated change, and stores any replaced block
before advancing the durable cursor.
Missing material or output space is a waiting state, not a failed build.
Ambiguous block, permission, persistence, or output-delivery state fails closed
into `RECOVERY_REQUIRED`.

The construction-book scheduler heartbeat is always one tick:
`construction.blocks-per-cycle` is X consecutive pure world steps per batch,
and `construction.tick-period-ticks` is Y ticks between those pure batches. A
pure step has neither `requiredMaterial` nor `output`. Resource-bearing durable
transactions (input preparation/debit, world application, and output delivery)
remain eligible on every heartbeat; they do not receive the X-step batching or
the Y-tick delay.

The construction site presents a fixed, outward-facing menu plaque on each of
the four vertical sides. Each has an independent input scene and clearance check.
All four resolve the same current project, including after restart. Persisted
sitePanelFace values remain readable for existing projects.

Every book debit, step debit, and recovered-block delivery uses a durable
write-ahead receipt containing the exact source identity plus before/after
inventory slots. Replaying a receipt recognizes an already-applied effect,
finishes a provably partial effect, or refuses drift; it never blindly repeats
an item mutation after a crash or rejected journal write.

`BuilderConstructionResources.kt` is the sole material boundary for these
projects. It searches the online owner's nearby inventory plus vanilla chests,
trapped chests, and barrels in the configured shell outside the construction
bounds. Wilderness containers are allowed. A container in a Lands claim is
included only when the project owner's UUID has `INTERACT_CONTAINER` there;
that permission is checked once during discovery and again immediately before
inventory mutation. Never replace this with a check against the construction
site's claim, because a wilderness project may sit beside somebody else's
protected chest.

System/legacy physical books are deliberately separate from player-authored
registered books. `SystemBuildBookCatalog.kt` loads reviewed YAML metadata only.
`BuilderSchematics` opens the configured root through ArcCore's shared
`ArcSchematicService`; asynchronous loads enforce its path and size policies on use.
System books reference mutable catalogue paths without a schematic digest; replacing
the file changes its size/mtime/file identity and is reloaded on the next request.
Registered player-authored
books retain their separate content verification. Startup does not preload the schematic library. Consumers
keep no permanent schematic cache or WorldEdit clipboards. Core owns the bounded
expiring cache and native transforms; previews and plans use immutable snapshots.
Only reviewed entries are callable as system books because the root also contains
player schematics and operational test files. Nested extensionless IDs and exact
legacy suffixes are accepted without rewriting issued-book identity.
Catalogue entries can retain previous IDs in `aliases` after moving a file.
Aliases resolve to the same canonical definition and asynchronous load;
they never add duplicate choices to completion or starter pools. Conflicting
canonical IDs and aliases are rejected while loading metadata.

`BuilderBookRequests` fences deferred continuations by runtime generation,
player context, exact source item/slot and newest preview request. Activation and
copy quotes retain the fence through registry lookups. Administrative system-book
grants resolve catalogue metadata and immediately write the native book item,
without schematic I/O. The same catalogue supplies the canonical ID, title,
material policy, selector options and precomputed `block-count`. Geometry is
loaded on preview or project change. Only differing counts are held in memory
by canonical ID until catalogue replacement. Refusing an unmeasured grant is
synchronous so ARC can release the reward reservation safely. Preview rotations
have their own latest-transform fence, and confirmation waits for the transformed snapshot. Routine schematic
loads and interactions while a transform is pending stay silent in chat; preview
readiness and failures retain their existing feedback. Draft file writes and
their create-only publication/reconciliation remain domain-owned storage-worker
operations; loaded content verification is delegated to the shared service.

Player draft creation acquires a preparation lease before deferring work. Native
block-data conversion uses the shared capture pump; clipboard assembly, content
hashing and schematic encoding run on workers. The storage adapter captures its
generation's data root, schematic root and unchanged per-player book limit, so
accepted writes do not consult cleared global settings during shutdown. Quit,
cancel, changed clipboard, source slot, permissions or game mode invalidate
preparation before journal publication. An accepted durable write retains its
existing recovery contract.

`BuilderBookInteractionPolicy` is the canonical state machine for book clicks.
A player may own one block preview or one prepared build plan, never both.
Opening a new block preview discards an existing book plan first; air clicks
do not prepare or confirm construction. The owner sees the placement controls
automatically near the preview. The legacy plaque opens the inventory menu
when `preview.book-controls.enabled` is false. The command `/builder book menu`
opens the inventory controls as well. The runtime passes both
book presentation switches to `BuilderBookPreviewPresentation`, ticks it through
the existing one-tick UI loop, and gives genuine main-hand panel hits first
refusal before held-book world interaction. The presentation remains under the
existing asynchronous close owner. Adjust, quote, explicit payment/confirmation,
cancel and restore still route through `BuilderBookPreviewPresentationHost`.
The owner overlay uses the translated schematic bounds. It appears in Survival
and Creative within 16 blocks of the bounds while some of the footprint is ahead
of the player. Leaving that area or turning away hides the overlay and its hit
targets while preserving the preview. Pending transforms retain the visible
control plane and suspend actions until the updated schematic is ready. Entering
or leaving the explicit placement menu preserves the site, session and quote.
`BuilderToolsRuntime` updates catalogue books before capturing their exact
selector source. Joining and inventory admission also schedule one coalesced
pass over the current slots. It postpones work during previews, quotes or
leases. The pass refreshes the measured count, recognizes both legacy
paragraphs and preserves renamed items, unrelated rows, stack sizes and
selector identities. `BuildBookLore` uses the active placement mode and the
pack's translated control icons. Player-authored items keep their original PDC.
Delivery-pending and auction-tagged items are excluded.

Player-authored copying is author-only at both boundaries: the editor exposes
its copy button only to the blueprint creator, and `BuilderBookLifecycle`
revalidates authoritative blueprint ownership immediately before charging and
minting. A stored issue price describes a newly issued copy, not construction;
building never withdraws money.

System catalogue entries default to `materials-included`. Those books consume
only their physical book and create steps without material requirements. The
starter `viking.schem` book uses this policy. Its Sponge `Offset Y` is zero so a
ground anchor places the house on, rather than below, the clicked surface.
The same reviewed entry may opt ordinary chest steps into one namespaced
vanilla `container-loot-table`; durable replay verifies both block data and the
assigned table before advancing. Player-authored containers remain unsafe.
See `BUILD_BOOKS.md` for the maintenance command, live shared-root contract,
CMI kit boundary, and rollout checklist.

The MySQL integration suite belongs to GitHub Actions and must not be run
locally.

## Configuration and player-facing text

`BuilderToolsConfig` layers bundled `builder-tools.yml` with the generated
runtime override `builder-tools-runtime.yml`. It validates numerical bounds and
requires every locale to contain every plan-kind label. New player-facing text
belongs in both `locales.ru` and `locales.en` in `builder-tools.yml`.

`visual-preview.yml` maps every localized surface to the gallery renderer.
Update it when a new key is not already covered by the existing chat or
fragment globs.

### Operator configuration and reload

The bundled `modules/builder-tools.yml` is the policy source of truth. Its
operator-tunable groups are:

| Group | Keys and effect |
| --- | --- |
| `enabled`, `allowed-worlds`, `storage` | Gate the module, select worlds, and select the schematic root. `enabled`/worlds/root may be overlaid by `builder-tools-runtime.yml`. |
| `limits`, `timers` | Change caps, range, plan/clipboard/undo lifetimes, and journal retention. |
| `construction` | Container search radius, online-inventory range, tick period, probe budget, bounded per-project container cache, per-call resolution budget, sampled sound/particle feedback, and the construction-site outline/panel presentation. |
| `runtime` | In-memory health refresh period, player-recovery retry period, and progress cadence. Lifecycle health-log cadence remains platform-owned. |
| `preview` | World-surface refresh cadence/radius, asynchronous movement-window cadence, selection particle budget, nearest-block display budget, plan display range, guidance cadence, plan-title timings, book placement controls, and preview-plaque following. |
| `shop` | Read-only quote and auto-buy gates/limits. |
| `book-contracts` | Contract enablement/pricing, auction recovery retry, player-material summary limit, and MySQL settings. Contract enablement/pricing/SQL may be overlaid by the runtime file. |
| `safety` | Lands/CoreProtect requirements and the replaceable-material allowlist. |
| `locales` and `default-locale` | Player-visible messages, including `locales.*.reload.{success,busy,failed}`. Keep `ru` and `en` complete. |

The new scalar keys are read by `BuilderToolsConfig` at
`src/main/kotlin/ru/arc/buildertools/BuilderToolsConfig.kt:22-100` and their
bounds are enforced at `src/main/kotlin/ru/arc/buildertools/BuilderToolsConfig.kt:102-189`. Values not listed
as runtime overlays above are read from the base file, not from an arbitrary
runtime copy. The independent booleans `preview.book-controls.enabled` and
`preview.book-plaque.follow-player` default to `true` and also accept explicit
runtime-file overrides. The first selects world placement controls or the legacy
inventory placement menu; the second selects nearest-player preview-plaque
placement or its fixed face. Both are strictly typed behavior settings and
require a runtime-generation replacement. They never enter the appearance-only
reload exception: an open selection, book preview, or confirmation refuses the
change as `busy` and keeps the active settings until that state is drained.
Reload also validates the tooltip templates in `auto-build.yml` and the
catalogue IDs, aliases and count types in `system-build-books.yml` when enabled. [Reload preflight](src/main/kotlin/ru/arc/buildertools/BuilderToolsReload.kt)

Startup and an accepted administrator reload use `ConfigFileSnapshot` to
capture the YAML inputs synchronously. Preparation uses those captured bytes
in an isolated staging directory to build the full catalogue, validate paths,
and preserve operator values and unknown keys through arc-core's
`mergeMissingFromBundled`. Native material checks and runtime installation run
in the same maintenance call.
`BuilderToolsConfiguration` publishes the prepared in-memory configuration as
one generation. Books and menus read that generation directly; their getters
do not reopen files or enter `ConfigManager`'s filesystem-backed lookup.

Before publication, input fingerprints must still match the validated candidate.
Publication snapshots the exact bytes and POSIX permissions of both writable
files. Each merge-forward is a single-file replacement through arc-core
`Config.saveStrict`; exact rollback restores use `AtomicFileStore`. The two
files are not one cross-file transaction. Publication or activation failure
therefore closes the candidate, restores exact snapshots, and recreates the
previous prepared runtime in order. Rollback failure takes the fail-closed
path.
Malformed YAML, wrong scalar types, missing required files, invalid
limits/locales, and enabled catalogue/auto-build failures reject the candidate.
Disabled mode still validates shared schema, limits, timers and locales; only
integrations that are genuinely inactive, such as catalogue digests and
contract SQL connectivity, are deferred until enablement.

Use `/builder reload` exactly (no extra arguments). It is available to console
or a sender with `arcbuild.admin.reload`, declared as an operator permission in
`src/main/resources/plugin.yml:18-21,81-83`. The tab completer adds `reload`
only for that permission (`src/main/kotlin/ru/arc/buildertools/BuilderToolsModule.kt:79-90`);
it is not exposed to unauthorized senders. Console uses the default locale;
players use their locale. The three reload messages are declared in both
locale trees at `src/main/resources/modules/builder-tools.yml:225-234,840-849`.

An ordinary accepted reload is a runtime-generation replacement. The exact
appearance leaves under `construction.site.panel` are the narrow exception:
after strict validation, a semantic fingerprint of every other consumed YAML
value must match the active prepared configuration. This includes auto-build,
runtime overrides, system book definitions and unknown keys. Only that match
allows an in-place plaque update while selections or confirmations remain open;
starting/recovering still refuses reload. A mixed edit observes the normal busy
barrier as one transaction. Duplicate mapping keys and malformed appearance
parents are rejected before Core getters can normalize them; fingerprinting uses
Core's canonical serialization in disposable staging, never the live files.

For runtime-generation replacement, the active-state barrier is checked first. A safe candidate is then
strictly parsed and validated while the old runtime is intact. The same
maintenance call closes the old runtime, finishes its accepted I/O, publishes
configuration, and installs the replacement. Consequently
all settings consumed by `BuilderToolsRuntime` are applied together, but the
following states must be drained first:

| Refusal | Meaning |
| --- | --- |
| `STARTING_OR_RECOVERING` | Runtime is closing/starting, recovering, recovery-blocked, or has pending player recoveries. |
| `ACTIVE_OPERATION` | Any ordinary player operation lease is active. |
| `DURABLE_BOOK_FLOW` | Book/recovery locks, delivery-space waiters, release backlog, or book recovery is active. |
| `PENDING_PREVIEW` | A pending ordinary preview or planned construction project exists. |
| `VOLATILE_PLAYER_STATE` | A selection, clipboard, or global book preview is still open. |
| `ACTIVE_CONSTRUCTION` | A construction write or completion cleanup is currently crossing its durable boundary. Stable persistent projects are recreated from their journal by the new runtime and may continue through reload. |

These checks are the exact predicates in
`src/main/kotlin/ru/arc/buildertools/BuilderToolsRuntime.kt:2293-2311`.
Selections, clipboard contents, and global book previews are included in the
barrier; `/builder reload` reports `busy` and leaves the old generation intact
until they are closed. A runtime close still clears previews, selection, and
clipboard (`src/main/kotlin/ru/arc/buildertools/BuilderToolsRuntime.kt:2352-2379`).
Do not use reload as a way to interrupt an ordinary live operation. Durable
construction projects are the exception: when no construction write is in
flight, the replacement runtime reloads their records, rebuilds their site
displays with the new configuration, reacquires their locks, and continues.

Reload outcomes are fail-closed:

- `busy` leaves the old runtime untouched; wait for the reported state to drain
  and retry.
- `failed` leaves the old generation in service when preflight fails. If a
  later activation or publication step fails, the candidate is closed, exact
  file snapshots are restored when publication had begun, and the previous
  config/runtime is recreated
  (`src/main/kotlin/ru/arc/buildertools/BuilderToolsReload.kt:68-93,325-389`).
  Never hand-edit live state to “finish” a partial reload.
- If rollback also fails, the service returns a rejected result with a
  rollback failure, logs both failures, marks health down, and disables the
  plugin (`src/main/kotlin/ru/arc/buildertools/BuilderToolsModule.kt:142-155`).
  Treat that as disabled/fail-closed and restart ArcBuilder after correcting the
  files.

`enabled: true -> false` is a controlled disable: after the same barrier, the
runtime is closed and `/builder` returns the disabled message. `false -> true`
must pass the enabled candidate checks and construct all runtime owners; on any
failure it remains disabled. `/builder reload` itself remains available while
disabled because module routing handles it before the runtime
(`src/main/kotlin/ru/arc/buildertools/BuilderToolsModule.kt:64-74,104-159`).

An operator disabling the feature with unresolved durable journals must resolve
those records before later re-enabling it. Disabled configuration retains its
existing behavior and does not start recovery or hold a global gameplay barrier.
The supported enabled startup path installs native protection before asynchronous
configuration loading and hands it to runtime recovery without a gap. It isolates
interrupted players and positions before sliced restoration, then releases each
lease only after exact durable acknowledgement.

Changing `plugin.yml`, permissions, command declarations, soft dependencies, or
the Paper entry point requires a server restart; those are bootstrap metadata,
not runtime settings. Changing a schematic root, MySQL identity, or book
catalogue is reloadable only after a deliberate data/path review and a fully
drained durable state. The optional `server-id` in
`builder-tools-runtime.yml` is read only during plugin enable
(`src/main/kotlin/ru/ruscrafting/builder/paper/ArcBuilderPlugin.kt:27-34`), so
changing it requires a restart and is not a `/builder reload` setting. If a
change must preserve active operations, recoveries, book leases, or persistent
construction projects, schedule a restart instead.

Compact player summaries should use localized MiniMessage hover text for
domain terms or metrics whose meaning is not obvious from the label alone. The
visible line remains short; the hover explains what the value includes and how
it affects the operation. Never put a required action, warning, price, or
destructive consequence only in hover text. Keep the explanation in both
supported locales and cover the interactive tags with a focused localization
test.

## Tests and build

Controller tests live beside their production feature under
`src/test/kotlin/ru/arc/buildertools/`. The main end-to-end boundary is
`ArcBuilderMockBukkitJourneyTest`: it exercises the real command executor,
events, scheduler, previews, journal, inventory exchange, confirmation, and
undo while replacing only external persistence.

Allowed local verification:

```bash
./gradlew --no-daemon test shadowJar
python3 ../arc-core/scripts/verify_consumer_architecture.py .
```

Do not run `integrationTest`, Testcontainers, Docker, or the transitive
integration gate locally. The production artifact is
`build/libs/ArcBuilder-1.0.5.jar`.

## Adding another selection operation

Use this checklist instead of rediscovering the runtime:

1. Add a focused controller and host interface. The controller may plan exact
   changes but must not mutate the world.
2. Add the `BuilderPlanKind`, `BuilderFeature`, and `BuilderRootCommand` entries.
3. Wire the host and command branch in `BuilderToolsRuntime` through
   `newPlan` and `preparePlan`.
4. Declare the permission and umbrella child in `plugin.yml`.
5. Add both locale labels, help text, and any new validation/preview keys.
6. Write a failing player-visible or controller test first. Cover the exact
   block types included, excluded neighbors, no mutation before confirmation,
   and the relevant bounds or protection behavior.
7. Run the allowed local verification above and keep MySQL integration in CI.
8. Update this file if the ownership or transaction flow changed.

Deployment is owned by the sibling operations repository and remains a
separate fact from a successful build.

## Administrative instant construction

`BuilderInstantConstruction` finishes existing projects for holders of
`arcbuild.admin.construction`. It persists an additive nullable administrator ID
on the existing WORLD_PREPARED record before applying up to 4096 plan steps per
batch (an atomic paired block can also apply its companion). Most houses finish
in one batch. This is creative administration: remaining material debits and
unissued replacement outputs are waived, and no operation-progression event is
emitted. Existing in-flight resource receipts settle before switching modes.
The plan, original costs and steps remain immutable audit data.

The existing DurableRecordJournal, construction region locks, protection checks,
world/metadata adapter, and completion finalizer remain the owners. On restart,
instant WORLD_PREPARED is replayed by exact before/after state, with no resource
exchange. Cursor advancement is committed after the batch. Already-applied
steps and metadata repair are idempotent; unexpected world drift stops for
recovery. A metadata-only repair follows the existing ordinary construction
rule. Instant runs do not expose a misleading pause action.

Book previews retain their placement geometry. Construction uses the book
anchor for height and centers a plaque on each side of the occupied bounds at
that height, including the bounded upward escape. On small plans, the outward
gap grows enough to keep adjacent signs from crossing. The outline still encloses
the full plan. A close event permits a fresh right-click on the same project even
inside the native duplicate window. Paired packets without a close stay suppressed.

## System-book house selector

Schema 6 books may persist a bounded list of reviewed system catalogue IDs;
`buildingId` is the current selection. Older single-house books remain readable.
`/builder systembook give <player> <default.schem> [alternative.schem,...]` verifies
all options and issues one book with the requested default. Shift-right-click
opens the house selector; its settings button preserves access to rotation and
offsets. Selection validates the exact held stack, resets placement offsets,
closes the previous preview and prepared book plan, and rewrites the same stack.
Each construction consumes one book using the existing durable book-cost flow.
Material and chest-loot policies continue to come from the selected catalogue
entry. Player-created registered books cannot carry selector options.

Preview and construction plaques have two fixed opposing text faces, each at
2x scale with a small separation to prevent coincident surfaces. Their clickable
area covers the full scaled text envelope plus 0.1 block of padding per edge;
configured interaction dimensions are minima. Both faces share updates and cleanup.
Plaque titles use the localized ArcBuilder prefix on both sides.
`BuilderWorldPlaque` supplies this authored appearance to `PacketDisplayScene`.
Stable part keys retain packet entity IDs across text, progress and pose changes;
a new book session or immutable construction source replaces native input IDs
so queued interactions cannot act on a different project context.

Construction-site cancellation uses a two-click owner/admin confirmation. The
existing pause request queue drains any in-flight material/output exchange before
writing CANCELLED at ACTIVE, WAITING_MATERIALS or PAUSED. Terminal cleanup removes
the panel and region lock. Placed blocks and spent resources are not refunded;
recovery-held and instant-build projects cannot be cancelled through this menu.

Preparing a construction plan retains its clickable world plaque and placement
snapshot. The plaque and chat shortcut open the same placement menu;
plan removal (start, cancellation, replacement, expiry) clears this retained
entry point without restoring a discarded plan.

`BuilderBookPreviewPresentation` keeps each pending preparation callback scoped
to its originating request. Closing or cancelling invalidates that request;
an old response cannot confirm a newly opened session. Editing a prepared plan
first restores its placement and discards the old confirmation. A paid draft
calculates and displays its activation price in the same green button before
a subsequent click may charge it; a changed quote must be displayed again.

## Construction validation boundary

Construction creation and the durable store retain full plan, exchange and
transition validation. `tickValidated` consumes only records already checked by
that boundary. In-memory transition proposals check changing progress, receipts,
immutable identity and legal state transitions without rescanning every block;
the store fully validates proposals before committing them. The site display
consumes those checked records and reuses its layout while the plan, steps,
anchor and orientation remain unchanged.

Construction region acquisition and release use budgeted leases. Provisional
positions remain protected until acquisition succeeds or cleanup completes;
lease identity prevents an old release from unlocking a newer acquisition of
the same project. Resource menus build an immutable suffix index on a worker
for each exact step-list source, rather than scanning all remaining steps on
every refresh. Site layout and large preview coordinate/bounds preparation also
run asynchronously; source tokens reject results superseded while calculating.

## Nonblocking construction activation and site visuals

Confirmation captures the book receipt and reserves the project area on the
server thread. The initial PREPARED record is validated, encoded and committed
on the existing storage executor; pending player starts and construction writes
fence duplicate starts and reload. Only a confirmed durable record enters the
ordinary construction tick loop. That loop reconciles the exact inventory
receipt before debiting and commits ACTIVE asynchronously. A new receipt must
match the entire source inventory **before** the first debit. Dropping the last
item can create the same image as the intended debit. A move, departure or death
before the attempt cancels an unspent book or returns its material step to
WAITING_MATERIALS. During an orderly shutdown the final storage task retires
only tokens that the live service knows were never attempted. A crash without
that proof leaves an ambiguous exchange for review. A confirmed pre-debit
cancellation releases the reservation and does not start the cooldown. The
cooldown is unchanged for an activated book or a legacy cancellation without
a debit flag.

### Leaving a construction

The construction heartbeat renews a loaded site's chunk tickets while its live
owner is nearby. The grace period is 120 seconds after the last observation.
Only already loaded chunks with both surrounding rings loaded can be held.
The cap is 16 per site and 64 total. Stops, pauses, retirement of the exact
world instance and runtime close release leases. The scene itself owns no
tickets. Work needing an unloaded chunk waits for the existing world. A pending
teleport never generates missing terrain or follows an old player connection.

Every project stays bound to its original world UUID. If the dimension is gone,
the historical card shows its progress and coordinates, with no navigation.
The project is omitted from the active tick and owner admission indexes. Its
area and physical holders retain their exact world identity. Restoring a world
by name, rewriting a receipt or issuing a replacement manually is never part of
startup recovery.

### Personal construction returns

An OUTPUT_PENDING record exists only after the actual terrain change. Verify
the current block, including owned metadata, before advancing. A door or bed
companion yielding a replacement must also match its prior atomic primary.
The worker stages the item by project UUID and zero-based cursor, then commits
the cursor. Only that read-back advance makes a deposit spendable. A restart
between writes keeps it separate from stock until the world check succeeds.
Startup joins the two journals and the next account write folds in the proof.
The high-water mark survives collection and expiry. Legacy DELIVERING_OUTPUT only observes the existing
after image. A missing item cannot prove that the first delivery failed.
Legacy WAITING_OUTPUT_SPACE could also be written after an uncertain delivery
and requires review.

The backend owning the site keeps a journal in
`data/builder-construction-returns/<player UUID>.json`. A malformed account
is quarantined independently. The player's chest is available via
`/builder projects` and `/builder returns`, including after completion.
The item plan uses exact metadata and storage slots. The worker reserves a
token and quantity, Paper rechecks session identity and every slot, then
applies one inventory change. Only a verified durable inventory and matching
token allow the journal to subtract the delivered portion. A failed claim
before mutation releases its reservation. An uncertain claim after mutation
retains it until the exact receipt is confirmed. Never restore slot snapshots
over a newer session and never reinsert an uncertain delivery.

Spawn and Survival set `safety.require-husksync`. A missing or incompatible
provider closes the affected path. HuskSync 4.1 shares the receipt as custom
data under `arc:builder_returns` with a separate token per issuing backend.
The SQL check runs on a separate worker and verifies the saved snapshot ID
and data. A non-blocking timer separates the return snapshot from a later
disconnect even on second-precision databases. The session, current snapshot
and clock are checked again before insertion. On standalone servers only, native local saves are verified against
the player data file. This is separate from the construction journal.

Every five minutes a pass considers up to 16 unreserved balances. It requires
30 full days without network activity, fresh proxy observations, an intact
activity history and matching reads of the account revision and session.
Login and logout fence local work. A recent observation, missing history,
unavailable service or ambiguous exchange preserves the balance. Expiry clears
only confirmed remaining stock, keeps the cursor and schedules one notice.
Debug fields `world_waiting`, `return_boxes`, `return_staged`, `return_pending`
and `return_blocked` report counts without scanning directories on Paper.
`return_check` gives the last activity check result. The current telemetry API
preserves the first gap indefinitely. With a recorded gap, keep the items
until the writer can prove a new continuous interval. Never clear a gap by age.

The history API reports one logical proxy writer even on networks with
multiple ingress processes. Its closed interval can lag by up to 120 seconds.
Delivered events in that interval's tail, live roster changes, active leases
and fresh activity timestamps veto expiry. These services and the local
journal have no common transaction. A lost event on every independent
source or a new connection during the final filesystem commit cannot be
excluded by the network APIs.

### Site visuals

Construction-site outlines and both plaque faces use `PaperPacketDisplays`:
no native Display entities, chunk loads or chunk tickets. Adjacent native Interaction
strips preserve the existing right-click contract and are created only where
their bounds are already loaded. Each strip is at most three blocks wide (four
strips at the default text width), avoiding a text-wide square X/Z click proxy.
Chunk loading restores those hitboxes without rebuilding
packet visuals. Exact legacy ownership tags are cleaned on startup/chunk load;
client visibility, replay and async packet delivery belong to the shared owner.

Both book and site plaques use `PaperSpatialControls` for fresh eye-plane hits,
native interaction reach, audience, occlusion, duplicate-event suppression and
the existing early main-hand right-click policy. The Builder callbacks retain
owner/admin book access and public site inspection; mutation authority remains
in the existing menus. Book scenes have world scope: an ordinary same-world
teleport does not discard a retained placement gateway, while owner quit and
domain teardown still remove it.

`PaperSpatialSpace` first searches up to two blocks outward from the authored face,
then permits the existing half-block upward/sideways fallback if no forward pose fits.
That search reads real Bukkit collision shapes; it cannot see client-only schematic
BlockDisplays. Book panels therefore scan the immutable transformed schematic's
actual non-air blocks, excluding barrier and structure-void keep-world cells, on the
existing planning worker. Each owner has one calculation in flight and one replaceable
latest source; cancelling or reopening a preview keeps the old worker counted until it
finishes. One result is retained per snapshot, anchor, face and label;
source tokens reject replaced or closed calculations, and the previous complete scene
stays visible until its replacement is ready. Construction panels use their immutable
steps and reserve the largest progress-label height once per source. Both paths clear
whole occupied voxels (`max + 1`) only where the full text band and its bounded fallback
can overlap them. The authored pose discards an old real-world escape when it changes;
Core then finds the nearest real clearance and permits only outward offsets.
Only the text and its native target move: site outlines, persisted anchors,
orientation and construction plans do not. When no pose fits, the plaque and
target hide while the outline and domain entry points remain. An eligible nearby
observer triggers cached obstacle refresh every five ticks in the existing
display capture loop, including hidden-plaque recovery; there is no extra timer
or construction-step scan. Input also rechecks the current translated visual
volume, rejecting a newly obstructed edge before that refresh runs.

The placement volume is independent of culling metadata. Its conservative width
uses the authored text wrap width
at scale 2. Minecraft 1.21.11's renderer anchors text at the bottom and advances
ten pixels per line at 0.025 blocks per pixel before scale; Builder therefore
centers the volume above the authored text pose. Native targets and adjacent two-sided
input planes follow this same envelope without moving that pose.
Unknown/private glyphs reserve an authored line and supplementary characters are
counted by code point; the fallback preserves word boundaries and allows the
extra bold pixel even after flattening component decorations. This is a
conservative font bound, not native-client pixel measurement; scale and text are
preserved. Core still validates the current hit plane, native reach, audience and
clear ray before the existing domain callback runs.
