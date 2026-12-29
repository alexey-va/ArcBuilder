# Real Paper tests

From the plugin root, use Java 25 and the sibling arc-core checkout at the
revision pinned in the E2E workflow. The shared action verifies Paper 26.3
build 277, ARC, ArcCore and PacketEvents. The Mineflayer clients use
Minecraft 26.3 protocol 777. These tests exercise server behavior and packets.
They do not render the Minecraft client.

```bash
bash ../arc-core/.github/actions/paper-e2e/prepare.sh
TEST_TIMEOUT=60000 bash ../arc-core/.github/actions/paper-e2e/run.sh build/plugwright --shared-client plugwrightTest
```

The Gradle preparation task also validates both plugin descriptors, SHA-256
values, and ownership of the schematic, onboarding and quest HUD APIs. It
writes a receipt under `build/e2e-runtime/`. Plugwright uses Node 22.14.0
and installs Vault 1.7.3, LuckPerms 5.5.95 and WorldEdit 7.4.6.
GitHub Actions runs this suite separately from JVM and MySQL tests, checks
that npm left the lockfile unchanged and retains Paper logs and the receipt.

The disposable server binds to localhost:25565 and accepts offline test bots.
Its generated world and plugin data are reset for each run. Do not point this
fixture at a running server. CoreProtect auditing is disabled only in this
fixture; WorldEdit is present so Paper can register the real builder listeners.
The disabled catalogue entry is metadata only; its dummy schematic is never
loaded or offered as a building book. Provider registration is available because
WorldEdit loads before ArcCore; this fixture does not preload the library.

The tests cover denied command access and a survival player selecting two
blocks, previewing a replacement without changing world blocks, confirming the build,
then undoing it. Server block queries, a second client's block updates and
inventory counts verify the result. A second builder with the same permission
and sufficient materials cannot confirm another player's preview.
Spending one refunded plank blocks undo until the plank is replaced. A second
undo cannot redeem the same operation. Cancellation rejects a stale
confirmation and creates no undo record. Insufficient materials
leave both blocks and inventory untouched; supplying the missing item allows
one commit, and a repeated confirmation cannot duplicate returned materials.

The hand-tools journey checks the private layer displays with two clients.
A Survival builder spends four planks and recovers them only once. The wrench
cycles a log in both directions. In Creative, a left click rotates the log
without mining it and the wand fills a nine-block layer without spending stock.

The projects journey opens an empty six-row menu, checks the personal chest
in slot 47 and clicks it. Both the command and menu must explain which server
owns returns. The test verifies that the chest icon cannot be taken.

Paid material purchases, protection integrations, build-book placement and
database recovery remain outside this suite. Existing JVM and MySQL tests
remain in place.
