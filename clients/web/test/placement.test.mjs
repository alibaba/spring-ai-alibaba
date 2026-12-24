import { test } from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
const { chromium } = createRequire(
  new URL(
    "../../../cloud-agents/control-plane/console/package.json",
    import.meta.url,
  ),
)("playwright");
test("One browser placement dialog handles cloud, offline device and local views", async (t) => {
  const browser = await chromium.launch({ headless: true });
  t.after(() => browser.close());
  const page = await browser.newPage({ viewport: { width: 390, height: 780 } });
  page.setDefaultTimeout(5000);
  await page.route("https://test.invalid/**", (route) =>
    route.request().url().endsWith(".js")
      ? route.fulfill({
          path: "clients/web/dist/placement.js",
          contentType: "application/javascript",
        })
      : route.fulfill({
          contentType: "text/html",
          body: '<button id="trigger">执行位置</button>',
        }),
  );
  await page.goto("https://test.invalid/");
  await page.addStyleTag({ path: "clients/web/public/placement.css" });
  await page.evaluate(async () => {
    const { mountPlacement } = await import("/placement.js");
    const view = (window.state = {
      revision: 1,
      portable: true,
      tools: {},
      blockers: [],
      model: "test",
      harness: "pi",
      availableTools: ["read_file"],
      devices: [
        {
          deviceId: "my-laptop",
          inference: true,
          workspace: "demo",
          modelEndpoint: "https://model.test",
          manifest: "1234",
          tools: ["read_file"],
          confirmation: "private-token",
        },
      ],
    });
    const session = {
      placement: async () => structuredClone(view),
      configurePlacement: async (prev, data) => {
        window.recorded = { revision: prev.revision, data };
        return Object.assign(view, data, { revision: 2 });
      },
    };
    window.attach = (cloud) =>
      (window.panel = mountPlacement(
        document.querySelector("#trigger"),
        session,
        cloud,
      ));
    window.attach(true);
  });
  await page.click("#trigger");
  const dialog = page.getByRole("dialog");
  const save = dialog.getByRole("button", { name: "确认切换" });
  assert.ok(await save.isDisabled());
  await dialog.getByLabel(/Harness/).selectOption("my-laptop");
  await dialog.getByLabel("read_file").selectOption("my-laptop");
  const text = await dialog.innerText();
  assert.match(text, /https:\/\/model.test/);
  assert.match(text, /保存在云端/);
  assert.doesNotMatch(text, /private-token/);
  await save.click();
  await dialog.getByText("执行位置已更新").waitFor();
  assert.deepEqual(await page.evaluate(() => window.recorded), {
    revision: 1,
    data: { harnessDevice: "my-laptop", tools: { read_file: "my-laptop" } },
  });
  await page.evaluate(() => {
    window.state.devices = [];
    window.state.blockers = ["unfinished_turns"];
  });
  await dialog.getByText("刷新设备").click();
  await dialog.getByText(/还有未结束/).waitFor();
  assert.ok(await save.isDisabled());
  await page.evaluate(() => {
    window.panel.dispose();
    window.attach(false);
  });
  await page.click("#trigger");
  await dialog.getByText(/会话保存在当前 App Server/).waitFor();
  assert.equal(await save.count(), 0);
});
