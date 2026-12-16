"""RUMI-416: compile_app returns a verdict IN TERMS OF THE MODEL, through the real MCP and REST service.

Takes the app build_model_and_compile.py made (its onPlaceOrder handler calls message.getQty()) and:
  1. compile_app succeeds on it as built;
  2. rename_field qty -> quantity breaks that handler, and compile_app returns ONE structured error in
     the handler, attributed to message PlaceOrder, field qty, with a note naming the fields it has;
  3. renaming back makes compile_app succeed again.
Every MCP test mocks HTTP and every unit test parses captured output; this is the only check that the
service really runs the build and the attribution survives the trip to the tool.
"""
import asyncio, json, os, sys
from rumi_appbuilder_mcp.server import build_server

failures = []

def check(label, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + label + ("" if cond else "  -- " + detail))
    if not cond:
        failures.append(label)

async def main(root):
    mcp = build_server(os.environ.get("BASE", "http://127.0.0.1:13200"))

    async def call(t, **kw):
        r = await mcp.call_tool(t, kw)
        return r[1] if isinstance(r, tuple) else r

    ok = await call("compile_app", app_root=root)
    check("compile_app succeeds on the app as built", ok.get("success") is True, json.dumps(ok)[:400])
    check("a success carries no errors", ok.get("errors") == [], json.dumps(ok)[:400])

    await call("rename_field", app_root=root, service="proc", scope="messages", type="PlaceOrder", name="qty", to="quantity")
    bad = await call("compile_app", app_root=root, service="proc")
    errors = bad.get("errors") or []
    check("compile_app reports the broken handler as a failure", bad.get("success") is False, json.dumps(bad)[:400])
    check("exactly one structured error", len(errors) == 1, json.dumps(errors)[:600])
    if errors:
        e = errors[0]
        a = e.get("attribution") or {}
        check("the error is in the handler, with a line", (e.get("file") or "").endswith("/Main.java") and isinstance(e.get("line"), int), json.dumps(e)[:400])
        check("it is hand-written code, not generated", e.get("generated") is False, json.dumps(e)[:400])
        check("attributed to message PlaceOrder", a.get("kind") == "message" and a.get("type") == "PlaceOrder", json.dumps(a))
        check("attributed to field qty", a.get("field") == "qty", json.dumps(a))
        check("the note names the fields the message has", "has no field 'qty'" in (a.get("note") or "") and "quantity" in (a.get("note") or ""), json.dumps(a))
        check("the attribution names the model file", (a.get("modelFile") or "").endswith(".xml"), json.dumps(a))

    await call("rename_field", app_root=root, service="proc", scope="messages", type="PlaceOrder", name="quantity", to="qty")
    again = await call("compile_app", app_root=root)
    check("compile_app succeeds again once the model matches the handler", again.get("success") is True, json.dumps(again)[:400])

asyncio.run(main(sys.argv[1]))
if failures:
    print("compile verdict FAILED: " + ", ".join(failures))
    sys.exit(1)
print("compile verdict verified end to end")
