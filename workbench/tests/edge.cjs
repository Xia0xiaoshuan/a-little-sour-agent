const { chromium } = require("playwright");
const assert = require("node:assert/strict");
(async () => {
  const [base, output] = process.argv.slice(2);
  const browser = await chromium.launch({ channel: "msedge", headless: true });
  try {
    for (const [kind, width, height] of [
      ["desktop", 1440, 900],
      ["mobile", 390, 844],
    ]) {
      const page = await browser.newPage({
        viewport: { width, height },
        isMobile: kind === "mobile",
        hasTouch: kind === "mobile",
      });
      const errors = [];
      page.on("pageerror", (e) => errors.push(e.message));
      const button = (name) => page.getByRole("button", { name, exact: true });
      const check = async (label) => {
        const dims = await page.evaluate(() => [
          document.documentElement.scrollWidth,
          innerWidth,
        ]);
        assert.ok(dims[0] <= width, kind + " " + label + " " + dims);
      };
      await page.goto(base);
      await page.getByRole("heading", { name: "工作台概览" }).waitFor();
      await page.locator(".hero-copy p").filter({ hasText: "game" }).waitFor();
      await page.screenshot({ path: output + "/workbench-" + kind + ".png" });
      await check("home");
      await page.locator(".layer-card").filter({ hasText: "未来记忆" }).click();
      await page.getByText("Remember QA", { exact: false }).waitFor();
      await check("memory");
      await page
        .locator("nav")
        .getByRole("button", { name: "源码检索" })
        .click();
      await page.getByLabel("在项目中查找").fill("qa_lookup_token");
      await button("查找").click();
      await page.getByText(/README.md:1/).waitFor();
      await check("source");
      await page
        .locator("nav")
        .getByRole("button", { name: "文档预览" })
        .click();
      await button("word.docx").click();
      await button("加载更多").waitFor();
      assert.equal((await page.locator("pre").innerText()).length, 11999);
      await check("long Word");
      await button("加载更多").click();
      await page.locator("pre").filter({ hasText: "分页尾文" }).waitFor();
      assert.equal(
        (await page.locator("pre").textContent()).trimEnd(),
        "A".repeat(11999) + "😀分页尾文",
      );
      for (const [file, first, second] of [
        ["book.xlsx", "第一张", "第二张"],
        ["slides.pptx", "首张", "次张"],
      ]) {
        await button(file).click();
        await page.locator("pre").filter({ hasText: first }).waitFor();
        assert.ok(await button("上一节").isDisabled());
        await button("下一节").click();
        await page.locator("pre").filter({ hasText: second }).waitFor();
        assert.ok(await button("下一节").isDisabled());
        await button("上一节").click();
        await page.locator("pre").filter({ hasText: first }).waitFor();
      }
      assert.deepEqual(errors, []);
      await page.close();
      console.log(kind + " OK");
    }
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
