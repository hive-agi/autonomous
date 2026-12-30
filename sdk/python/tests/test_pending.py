import asyncio
import json
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent)]

from autonomous import Autonomous  # noqa: E402

GOLDEN = HERE.parents[2] / "test/golden/domain"


def waiting():
    """An app whose one tool runs until the test ends the call: `finish[i]` ends the i-th."""
    app, finish = Autonomous("x", pending_after_ms=0), []

    @app.tool(read_only=True)
    async def t():
        "d"
        finish.append(asyncio.Event())
        await finish[-1].wait()
        return 1
    return app, finish


class PendingTest(unittest.TestCase):
    def test_a_full_store_gives_up_the_answer_that_came_first(self):
        async def scenario():
            app, finish = waiting()

            async def call():
                return (await app.answer_async({"op": "call", "tool": "t", "actor": "ada"}))["pending"]
            first, second = await call(), await call()
            await asyncio.sleep(0.01)
            for event in (finish[1], finish[0]):
                event.set()
                await asyncio.sleep(0.01)
            for _ in range(999):
                await call()
            return [await app.answer_async({"op": "poll", "id": id, "actor": "ada"}) for id in (first, second)]
        mine, gone = asyncio.run(scenario())
        self.assertEqual(mine, {"ok": 1})
        self.assertEqual(gone.get("error", {}).get("type"), "unknown-pending")

    def test_who_may_collect_by_the_table_all_runtimes_share(self):
        async def answer_to(call, poll):
            app, finish = waiting()
            id = (await app.answer_async({"op": "call", "tool": "t", **call}))["pending"]
            await asyncio.sleep(0.01)
            finish[0].set()
            await asyncio.sleep(0.01)
            return await app.answer_async({"op": "poll", "id": id, **poll})
        for row in json.loads((GOLDEN / "pending-owner.json").read_text("utf-8"))["rows"]:
            with self.subTest(row["says"]):
                answer = asyncio.run(answer_to(row["call"], row["poll"]))
                if row["collects"]:
                    self.assertEqual(answer, {"ok": 1})
                else:
                    self.assertEqual(answer.get("error", {}).get("type"), "not-owner")


if __name__ == "__main__":
    unittest.main()
