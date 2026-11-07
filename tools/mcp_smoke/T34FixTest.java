package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * T34FixTest — regressions for T-124 / I-127, I-134, I-135 (containers).
 *
 * Framework-free like the other offline suites (source-pin scans; container
 * contents and standing-process timing both need a live client).
 *
 * What was wrong:
 *  - I-127: isContainerBlock mixed storage with workstations, so deposit and
 *    withdraw would happily target a furnace or crafting table (items land in a
 *    fuel/input slot or a crafting grid and come back on close, or burn), and
 *    the standing cycle's nearest-container locator could anchor on one.
 *    locateContainerBlock was also an x-major first-hit scan, not nearest-first.
 *  - I-134: withdrawItems never walked to the container — it checked reach
 *    immediately and returned out_of_reach, so any withdraw after a leg that
 *    left the bot elsewhere could never succeed. And the container baseline was
 *    only refreshed on open-container, so deposit/withdraw left memory stale.
 *  - I-135: stop(wait=true) only treated STOPPED as settled, so stopping an
 *    INTERRUPTED (death-paused) process burned the full STOP_WAIT_MS and then
 *    reported STOP_TIMEOUT although nothing was running.
 */
public class T34FixTest {
    static int fails = 0;

    static void check(String name, boolean ok, String detail) {
        if (!ok) { fails++; System.out.println("FAIL " + name + ": " + detail); }
        else System.out.println("ok   " + name);
    }

    static String src(String path) throws Exception {
        Path p = Path.of(path);
        if (!Files.isRegularFile(p)) {
            String srcProp = System.getProperty("hyfuse.src", "");
            if (!srcProp.isEmpty()) {
                for (Path d = Path.of(srcProp).getParent(); d != null; d = d.getParent()) {
                    if (Files.isRegularFile(d.resolve(path))) { p = d.resolve(path); break; }
                }
            }
        }
        if (!Files.isRegularFile(p)) {
            System.out.println("skip source scan: " + p + " not found (set -Dhyfuse.src)");
            return "";
        }
        return Files.readString(p);
    }

    static String body(String all, String signature) {
        int i = all.indexOf(signature);
        if (i < 0) return "";
        int open = all.indexOf('{', i);
        if (open < 0) return "";
        int depth = 0;
        for (int k = open; k < all.length(); k++) {
            char c = all.charAt(k);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return all.substring(i, k + 1); }
        }
        return all.substring(i);
    }

    /** Count occurrences of a literal. */
    static int count(String haystack, String needle) {
        int n = 0, i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) { n++; i += Math.max(1, needle.length()); }
        return n;
    }

    public static void main(String[] args) throws Exception {
        String containers = src("src/client/java/com/hyfuse/bridge/dispatch/ContainerTools.java");
        String engine = src("src/client/java/com/hyfuse/bridge/dispatch/StandingProcessEngine.java");
        String dispatcher = src("src/client/java/com/hyfuse/bridge/dispatch/ToolDispatcher.java");
        if (containers.isEmpty() || engine.isEmpty() || dispatcher.isEmpty()) {
            System.out.println("PASS T34FixTest: source unavailable, nothing to pin");
            return;
        }

        // ---- I-127a: storage and workstation are separate predicates ----
        String storage = body(containers, "static boolean isStorageBlock(");
        String workstation = body(containers, "static boolean isWorkstationBlock(");
        String anyContainer = body(containers, "static boolean isContainerBlock(");
        check("t34-storage-split-exists", !storage.isEmpty() && !workstation.isEmpty(),
                "isStorageBlock/isWorkstationBlock missing — storage is still mixed with workstations (I-127)");
        check("t34-container-is-the-union",
                anyContainer.contains("isStorageBlock(state)") && anyContainer.contains("isWorkstationBlock(state)"),
                "isContainerBlock is no longer storage||workstation, so the split has drifted");
        // Workstations must NOT be storage, and storage must NOT be workstations.
        for (String ws : new String[]{"furnace", "crafting_table", "smithing_table", "stonecutter", "brewing_stand"}) {
            check("t34-storage-excludes-" + ws, !storage.contains(ws),
                    "'" + ws + "' is classified as storage — a deposit into it is lost or burned (I-127)");
            check("t34-workstation-includes-" + ws, workstation.contains(ws),
                    "'" + ws + "' is not classified as a workstation");
        }
        for (String st : new String[]{"chest", "barrel", "shulker_box", "hopper", "dispenser", "dropper"}) {
            check("t34-storage-includes-" + st, storage.contains(st),
                    "'" + st + "' is not classified as storage");
        }

        // ---- I-127b: deposit and withdraw gate on storage + use storage-only lookup ----
        String deposit = body(containers, "static JsonObject depositItems(");
        String withdraw = body(containers, "static JsonObject withdrawItems(");
        check("t34-deposit-rejects-workstations",
                deposit.contains("!isStorageBlock(depositState)") && deposit.contains("not_storage"),
                "depositItems does not reject a workstation target (I-127)");
        check("t34-withdraw-rejects-workstations",
                withdraw.contains("!isStorageBlock(withdrawState)") && withdraw.contains("not_storage"),
                "withdrawItems does not reject a workstation target (I-127)");
        check("t34-deposit-locator-storage-only",
                deposit.contains("locateContainerBlock(client, args, true)"),
                "depositItems still locates any container, so it can pick a workstation");
        check("t34-withdraw-locator-storage-only",
                withdraw.contains("locateContainerBlock(client, args, true)"),
                "withdrawItems still locates any container, so it can pick a workstation");

        // ---- I-127c: nearest-first locator ----
        String locate = body(containers, "static BlockPos locateContainerBlock(Minecraft client, JsonObject args, boolean storageOnly)");
        check("t34-locator-storage-flag", !locate.isEmpty() && locate.contains("storageOnly"),
                "the storageOnly locator overload is missing (I-127)");
        check("t34-locator-nearest-first",
                locate.contains("bestDist") && locate.contains("if (d < bestDist)"),
                "locateContainerBlock still returns the first hit in scan order instead of the nearest (I-127)");
        check("t34-locator-column-prune", locate.contains("if (horiz >= bestDist) continue;"),
                "the nearest-first locator lost its column prune, so a whole 33x33x9 cube is scanned per call");
        check("t34-open-container-still-reads-workstations",
                containers.contains("locateContainerBlock(client, args, false)")
                        || body(containers, "static JsonObject openContainer(").contains("locateContainerBlock(client, args)"),
                "open-container lost its ability to read a workstation (deliberate split broken)");

        // ---- I-134a: both legs share one walk helper, and both call it ----
        String walk = body(containers, "static double selfNavigateToContainer(");
        check("t34-walk-helper-exists", !walk.isEmpty(),
                "selfNavigateToContainer is missing — the bounded walk was deleted or inlined again (I-134)");
        check("t34-walk-helper-sends-goto", walk.contains("#goto ") && walk.contains("#stop"),
                "the walk helper does not drive Baritone (#goto/#stop)");
        check("t34-walk-helper-bounded",
                walk.contains("navDeadline") && walk.contains("CLIENT_HOP_TIMEOUT_MS"),
                "the walk helper lost its deadline or bounded hop (N19: a wedged client thread hangs it)");
        check("t34-deposit-walks", deposit.contains("selfNavigateToContainer(client, pos)"),
                "depositItems no longer walks to the chest (I-015 would be back)");
        check("t34-withdraw-walks", withdraw.contains("selfNavigateToContainer(client, pos)"),
                "withdrawItems does not walk to the container, so it fails out_of_reach from anywhere "
                        + "but arm's length (I-134)");
        // Compare against the error PROPERTY, not the bare word: the explanatory
        // comment above the walk also contains "out_of_reach".
        String reachError = "result.addProperty(\"error\", \"out_of_reach\")";
        check("t34-withdraw-reach-check-after-walk",
                withdraw.indexOf("selfNavigateToContainer(client, pos)") >= 0
                        && withdraw.indexOf(reachError) >= 0
                        && withdraw.indexOf("selfNavigateToContainer(client, pos)") < withdraw.indexOf(reachError),
                "withdrawItems checks reach before walking, so the walk can never help (I-134)");

        // ---- I-134b: baseline refreshed after deposit AND withdraw ----
        String refresh = body(containers, "static void refreshContainerBaseline(");
        check("t34-refresh-helper-exists", !refresh.isEmpty(),
                "refreshContainerBaseline is missing (I-134)");
        check("t34-refresh-keeps-known-good-baseline", refresh.contains("contents.isEmpty()") && refresh.contains("return;"),
                "the refresh would overwrite a known-good baseline with an unreadable/empty one (server hides "
                        + "a closed chest's contents)");
        check("t34-refresh-delegates-to-record", refresh.contains("recordContainerBaseline(pos, blockName, contents)"),
                "the refresh does not go through recordContainerBaseline, so memory would not be updated");
        check("t34-deposit-refreshes-baseline",
                deposit.contains("refreshContainerBaseline(client, pos)")
                        && deposit.indexOf("closeContainer(client)") < deposit.indexOf("refreshContainerBaseline(client, pos)"),
                "depositItems does not refresh the container baseline after closing it (I-134)");
        check("t34-withdraw-refreshes-baseline",
                withdraw.contains("refreshContainerBaseline(client, pos)")
                        && withdraw.indexOf("closeContainer(client)") < withdraw.indexOf("refreshContainerBaseline(client, pos)"),
                "withdrawItems does not refresh the container baseline after closing it (I-134)");

        // ---- I-135: stop(wait) settles on every state the supervisor cannot advance ----
        String stopBody = body(engine, "static JsonObject stop(String name, boolean wait)");
        String settled = body(engine, "static boolean isTerminalOrSettled(");
        check("t34-stop-uses-settled-helper",
                stopBody.contains("isTerminalOrSettled("),
                "stop(wait=true) still waits on STOPPED only, so an INTERRUPTED process burns the full "
                        + "STOP_WAIT_MS and then reports STOP_TIMEOUT (I-135)");
        check("t34-settled-covers-stopped", settled.contains("\"STOPPED\""),
                "isTerminalOrSettled does not treat STOPPED as settled");
        check("t34-settled-covers-done", settled.contains("\"DONE\""),
                "isTerminalOrSettled does not treat DONE as settled");
        check("t34-settled-covers-parked", settled.contains("\"PARKED\""),
                "isTerminalOrSettled does not treat PARKED as settled");
        check("t34-settled-covers-interrupted", settled.contains("\"INTERRUPTED\""),
                "isTerminalOrSettled does not treat INTERRUPTED as settled — the I-135 hang is back");
        // The wait loop must not still hard-code a bare STOPPED comparison.
        check("t34-stop-wait-loop-not-stopped-only",
                count(stopBody, "\"STOPPED\".equals") <= 1,
                "stop() compares state to STOPPED in more than its already-terminal early return, so the "
                        + "wait loop may still be STOPPED-only");

        // ---- I-127d: the standing locator must not anchor a cycle on a workstation ----
        String locatorLambda = dispatcher.substring(
                Math.max(0, dispatcher.indexOf("int radius = 48;")) - 2500,
                Math.min(dispatcher.length(), dispatcher.indexOf("int radius = 48;") + 1500));
        check("t34-standing-locator-storage-only",
                locatorLambda.contains("isStorageBlock(client.level.getBlockState(q))"),
                "the standing cycle's nearest-container scan still accepts workstations, so a cycle can "
                        + "anchor on a crafting table and fail every deposit (I-127)");

        if (fails > 0) {
            System.out.println("FAIL T34FixTest: " + fails + " check(s) failed");
            System.exit(1);
        }
        System.out.println("PASS T34FixTest: all checks ok");
    }
}
