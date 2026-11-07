import subprocess, os
WS="/home/user/01_sandbox/38_HyFuse-workspace/HyFuse"
T="/home/user/p12/tree"
FILES=["src/client/java/com/hyfuse/bridge/HyFuseClient.java",
 "src/client/java/com/hyfuse/bridge/sense/EventBuffer.java",
 "src/client/java/com/hyfuse/bridge/sense/PolicyEngine.java",
 "src/client/java/com/hyfuse/bridge/dispatch/MoveTools.java",
 "tools/mcp_smoke/T37OxygenTest.java",
 "tools/mcp_smoke/run_suites.sh"]
hdr = """# P-12 — oxygen threshold (I-144)
#
# Status: PROPOSAL. Not applied to HyFuse/src. Baseline: the workspace tree as it
# ships, i.e. P-01..P-10 applied and P-11 NOT applied. Run P-11 first if you want
# both; the two touch only run_suites.sh in common, and the hunks are far apart
# (P-11 registers T36, this registers T37).
#
# Fixes I-144: survival:oxygen had no threshold and the oxygen event carried no
# level, so escape-water fired on the first lost air bubble. The two halves are
# coupled: PolicyEngine skips a threshold on a payloadless event (audit
# no_payload), so the seed threshold alone would silently DISABLE the reflex.
# This patch ships the level on the event, the threshold in the seed, and wires
# move's escape-water oxygenThreshold parameter, which was parsed and ignored.
#
# Touches C-104 (seed threshold) and C-105 (oxygen event payload). Both say "ask
# first"; this is the proposal that answers the question, not a landing.
#
"""
out=[hdr]
for f in FILES:
    a=WS+"/"+f; b=T+"/"+f
    src = a if os.path.exists(a) else "/dev/null"
    r=subprocess.run(["diff","-u","--label","a/"+f,"--label","b/"+f,src,b],capture_output=True,text=True)
    if r.stdout: out.append(r.stdout); print("changed:",f)
open("/home/user/p12/out.patch","w").write("".join(out))
print("bytes:", os.path.getsize("/home/user/p12/out.patch"))
