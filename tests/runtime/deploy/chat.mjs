import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { parseEnv } from "node:util";
import { lab, port, address, until } from "../e2e/lab.mjs";
import { AgentClient } from "../../../sdk/agent/runtime-ts/dist/index.js";
import { createRequire } from "node:module";

test(
  "two Web Chat devices share progress, approve and revoke",
  { timeout: 45000 },
  async (t) => {
    const { chromium } = createRequire(
      new URL(
        "../../../cloud-agents/control-plane/console/package.json",
        import.meta.url,
      ),
    )("playwright");
    const l = lab(t),
      api = await port();
    const h = l.host("node", ["clients/cli/dist/index.js", "serve"], {
      AGENTRT_APP_HOME: l.dir,
      AGENTRT_LOCAL_PORT: String(api),
    });
    await until(() => h.logs.includes("Runtime http"));
    const tokens = parseEnv(readFileSync(l.dir + "/local.env", "utf8"));
    const browser = await chromium.launch({ headless: true });
    t.after(() => browser.close());
    const errors = [];
    async function login(token, url, mobile = false) {
      const page = await browser.newPage({
        viewport: mobile
          ? { width: 390, height: 820 }
          : { width: 1240, height: 850 },
      });
      page.setDefaultTimeout(9000);
      page.on("pageerror", (e) => errors.push(e.message));
      await page.goto(url);
      await page.fill("#token", token);
      await page.click("#auth button");
      await page.waitForSelector("#list", { state: "attached" });
      await page.waitForSelector("#app");
      assert.ok(!page.url().includes(token));
      assert.ok(
        await page.evaluate(
          () => !localStorage.length && !sessionStorage.length,
        ),
      );
      return page;
    }
    const first = await login(tokens.AGENTRT_TOKEN, address(api));
    await first.fill("#agent", "review");
    await first.fill("#title", "Team chat");
    await first.click("#create button");
    await first.waitForSelector("#share");
    const url = first.url();
    const session = new AgentClient(address(api), tokens.AGENTRT_TOKEN).open(
      new URL(url).hash.slice(1),
    );
    async function grant(role) {
      await first.selectOption("#role", role);
      await first.click("#share button");
      await until(
        async () =>
          ((await session.members()).items.find((i) => i.subject === "reviewer")
            ?.role ?? "revoke") === role,
      );
    }
    await grant("viewer");
    const second = await login(tokens.AGENTRT_REVIEW_TOKEN, url, true);
    await second.getByText("Team chat", { exact: true }).last().waitFor();
    assert.ok(!(await second.isVisible("#compose")));
    await first.fill("#input", "build");
    await first.click("#compose button:last-child");
    await second.getByText("↳ build · approval").waitFor();
    assert.ok(!(await second.getByText("批准", { exact: true }).isVisible()));
    await grant("approver");
    await second.getByText("批准", { exact: true }).click();
    await Promise.all(
      [first, second].map((page) =>
        page.getByText(/Completed .*artifact-/).waitFor(),
      ),
    );
    await grant("editor");
    await second.fill("#input", "another build");
    await second.click("#compose button:last-child");
    await first.getByText("批准", { exact: true }).click();
    await first
      .locator("article")
      .nth(1)
      .getByText(/Completed .*artifact-/)
      .waitFor();
    await first.fill("#input", "third build");
    await first.click("#compose button:last-child");
    await second.getByText("↳ build · approval").waitFor();
    await second.fill("#input", "check failures first");
    await second.click("#steer");
    await first.getByText("check failures first", { exact: true }).waitFor();
    await second.fill("#input", "queued task");
    await second.click("#compose button:last-child");
    await first.getByText(/排队中/).waitFor();
    await first.locator("article").nth(3).getByText("取消任务").click();
    await second.getByText(/已取消/).waitFor();
    await second.context().setOffline(true);
    await first.locator("article").nth(2).getByText("取消任务").click();
    await first
      .locator("article")
      .nth(2)
      .getByText(/已取消/)
      .waitFor();
    await second.context().setOffline(false);
    await second
      .locator("article")
      .nth(2)
      .getByText(/已取消/)
      .waitFor();
    assert.equal(await second.locator("article").count(), 4);
    await grant("revoke");
    await second.waitForSelector("#compose", { state: "hidden" });
    assert.equal(await second.locator("article").count(), 0);
    // Seed the next directory page and a long transcript through the normal SDK.
    const sdk = new AgentClient(address(api), tokens.AGENTRT_TOKEN);
    for (let i = 0; i < 100; i++)
      await sdk.createSession({ sessionId: "chat-" + i, agentId: "review" });
    const long = await sdk.createSession({
      sessionId: "zz-paged",
      agentId: "review",
      title: "Long conversation",
    });
    const ids = [];
    for (let i = 0; i < 85; i++)
      ids.push((await long.submit("history-" + i)).turnId);
    await long.cancelBatch(ids);
    const paged = await login(tokens.AGENTRT_TOKEN, address(api));
    await paged.getByText("加载更多会话").click();
    await paged.getByText("Long conversation", { exact: true }).click();
    await paged.getByText("history-84", { exact: true }).waitFor();
    assert.equal(await paged.locator("article").count(), 40);
    await paged.getByText("按页查看历史消息").click();
    await paged.getByText("更早的消息").click();
    await paged.getByText("history-0", { exact: true }).waitFor();
    await long.submit("while browsing");
    await paged.getByText("返回实时会话").click();
    await paged.getByText("while browsing", { exact: true }).waitFor();
    assert.deepEqual(errors, []);
  },
);
