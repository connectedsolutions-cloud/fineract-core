const fs = require("fs"),
  path = require("path");
const puppeteer = require(path.join(process.cwd(), "node_modules/puppeteer"));
const fixture = JSON.parse(
  fs.readFileSync(path.join(process.env.CASHIER_VALIDATION_DIR, "native.json")),
);
if (!/^CFR-[a-f0-9]{8}$/.test(fixture.tag) || fixture.tenant !== "sandbox")
  throw Error("Synthetic sandbox fixture required");
const report = { tag: fixture.tag, checks: {}, errors: [] };
let browser, page;
const safe = (v) =>
  String(v).split(process.env.PMD_UI_PASSWORD).join("[redacted]");
async function option(pattern) {
  await page.waitForSelector("mat-option", { visible: true });
  for (const el of await page.$$("mat-option")) {
    if (pattern.test(await el.evaluate((e) => e.textContent))) {
      await el.evaluate((e) => e.click());
      return;
    }
  }
  throw Error("Option not found " + pattern);
}
async function flow(name, url) {
  await page.goto("about:blank");
  await page.goto("http://localhost:4200/#/" + url, {
    waitUntil: "networkidle2",
    timeout: 60000,
  });
  if(name === "fixed_cash_bank") {
    await page.waitForSelector('input[formcontrolname="closedOnDate"]');
    await page.$eval('mat-datepicker-toggle button',e=>e.click());
    await page.waitForSelector('.mat-calendar-body-today');
    await page.$eval('.mat-calendar-body-today',e=>e.closest('button').click());
    await page.waitForSelector('mat-select[formcontrolname="toSavingsAccountId"]');
    if(await page.$("mifosx-payment-method-field") || await page.$("mifosx-loan-cashier-notice"))throw Error("FD payout must credit savings without external cashier/bank controls");
    await page.screenshot({path:process.env.CASHIER_VALIDATION_DIR+"/fd-savings-bridge.png"});
    report.checks["ui.fixed_cash_bank"]={result:"passed",route:url,mandatorySavingsBridge:true,externalDeliveryOwnedBySavings:true};return;
  }
  await page.waitForSelector("mifosx-payment-method-field mat-select");
  const select =
    'mifosx-payment-method-field mat-select[formcontrolname="paymentTypeId"]';
  await page.waitForFunction(
    (sel) => {
      const el = document.querySelector(sel);
      return (
        el?.getAttribute("aria-disabled") !== "true" &&
        !!el?.querySelector(".mat-mdc-select-value-text")?.textContent?.trim()
      );
    },
    {},
    select,
  );
  report.stage = name + " bank";
  await page.$eval(select + " .mat-mdc-select-trigger", (e) => e.click());
  await option(new RegExp(fixture.tag + "Bank"));
  await page.waitForFunction(
    (tag) =>
      document
        .querySelector("mifosx-loan-cashier-notice")
        ?.textContent.includes(tag),
    {},
    fixture.tag,
  );
  let text = await page.$eval(
    "mifosx-payment-method-field",
    (e) => e.textContent,
  );
  if (
    !text.includes(fixture.tag + "bank") ||
    (await page.$("mifosx-loan-cashier-notice mat-select"))
  )
    throw Error("Bank notice/picker incorrect: " + text);
  await (
    await page.$("mifosx-payment-method-field")
  ).screenshot({
    path: process.env.CASHIER_VALIDATION_DIR + "/" + name + "-bank.png",
  });
  report.stage = name + " cash";
  await page.$eval(select + " .mat-mdc-select-trigger", (e) => e.click());
  await option(/Efectivo|Cash/i);
  await page.waitForSelector("mifosx-loan-cashier-notice mat-select");
  text = await page.$eval("mifosx-loan-cashier-notice", (e) => e.textContent);
  if (/loanCashier\.|cashierRouting\.|paymentDefaults\./.test(text))
    throw Error("Untranslated notice");
  await (
    await page.$("mifosx-payment-method-field")
  ).screenshot({
    path: process.env.CASHIER_VALIDATION_DIR + "/" + name + "-cash.png",
  });
  report.checks["ui." + name] = {
    result: "passed",
    route: url,
    bankAndCashNotices: true,
  };
  console.log("PASS ui." + name);
}
(async () => {
  try {
    const executable = puppeteer.executablePath();
    browser = await puppeteer.launch({
      headless: true,
      acceptInsecureCerts: true,
      executablePath: fs.existsSync(executable)
        ? executable
        : "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
      args: ["--no-sandbox", "--ignore-certificate-errors"],
    });
    page = await browser.newPage();
    await page.setViewport({ width: 1360, height: 1150 });
    page.on("pageerror", (e) => report.errors.push(safe(e.message)));
    await page.setRequestInterception(true);
    page.on("request", (req) => {
      const u = new URL(req.url()),
        i = u.pathname.indexOf("/api/v1");
      if (i >= 0) {
        if (!["localhost", "127.0.0.1"].includes(u.hostname))
          return req.abort();
        return req.continue({
          url: process.env.PMD_UI_API + u.pathname.slice(i + 7) + u.search,
          headers: {
            ...req.headers(),
            "fineract-platform-tenantid": "sandbox",
          },
        });
      }
      return req.continue();
    });
    await page.goto("http://localhost:4200/#/login", {
      waitUntil: "networkidle2",
      timeout: 60000,
    });
    await page.waitForSelector('input[formcontrolname="username"]');
    for (const [n, v] of [
      ["username", process.env.PMD_UI_USER],
      ["password", process.env.PMD_UI_PASSWORD],
    ])
      await page.$eval(
        'input[formcontrolname="' + n + '"]',
        (el, v) => {
          el.value = v;
          el.dispatchEvent(new Event("input", { bubbles: true }));
        },
        v,
      );
    await page.$eval("mifosx-login-form .login-button-first", (e) => e.click());
    await page.waitForFunction(() => !location.hash.startsWith("#/login"), {
      timeout: 45000,
    });
    const id = fixture.ids;
    for (const [name, url] of [
      [
        "savings_cash_bank",
        `clients/${id.client}/savings-accounts/${id.savings}/actions/Deposit`,
      ],
      [
        "fixed_cash_bank",
        `clients/${id.client}/fixed-deposits-accounts/${id.fd_ui}/actions/Premature%20Close`,
      ],
      [
        "recurring_cash_bank",
        `clients/${id.client}/recurring-deposits-accounts/${id.rd_ui}/actions/Deposit`,
      ],
    ]) {
      try {
        await flow(name, url);
      } catch (e) {
        report.checks["ui." + name] = {
          result: "failed",
          error: safe(e.message),
        };
        await page.screenshot({
          path:
            process.env.CASHIER_VALIDATION_DIR + "/" + name + "-diagnostic.png",
        });
      }
    }
    await page.goto("about:blank");
    await page.goto(
      `http://localhost:4200/#/clients/${id.client}/charges/${id.ui_client_charge}/pay`,
      { waitUntil: "networkidle2" },
    );
    await page.waitForSelector("mifosx-payment-method-field");
    let text = await page.$eval("body", (e) => e.textContent);
    if (
      (await page.$("mifosx-loan-cashier-notice")) ||
      !/collected at disbursal|cobraron al desembolsar/i.test(text)
    )
      throw Error("Accounting-only fee notice missing: " + text.slice(-1500));
    await (
      await page.$("mat-card")
    ).screenshot({
      path: path.join(process.env.CASHIER_VALIDATION_DIR, "accounting-fee.png"),
    });
    report.checks["ui.accounting_fee"] = {
      result: "passed",
      noCashierPicker: true,
    };
    await flow(
      "activation_savings",
      `clients/${id.client}/savings-accounts/${id.savings_activation_ui}/actions/Activate`,
    );
    await flow(
      "activation_fixed",
      `clients/${id.client}/fixed-deposits-accounts/${id.fd_activation_ui}/actions/Activate`,
    );
    await page.goto("about:blank");
    await page.goto(
      `http://localhost:4200/#/clients/${id.client}/recurring-deposits-accounts/${id.rd_activation_ui}/actions/Activate`,
      { waitUntil: "networkidle2" },
    );
    await page.waitForFunction(
      () =>
        document
          .querySelector("mifosx-payment-method-field mat-select")
          ?.getAttribute("aria-disabled") === "false",
    );
    if (await page.$("mifosx-loan-cashier-notice mat-select"))
      throw Error("Zero RD activation requests custody");
    await page.goto("about:blank");
    await page.goto(
      `http://localhost:4200/#/clients/${id.client}/fixed-deposits-accounts/${id.linked_activation_ui}/actions/Activate`,
      { waitUntil: "networkidle2" },
    );
    await page.waitForFunction(
      () =>
        document
          .querySelector("mifosx-payment-method-field mat-select")
          ?.getAttribute("aria-disabled") === "false",
    );
    await page.waitForSelector("mifosx-loan-cashier-notice mat-select");
    await (
      await page.$("mifosx-payment-method-field")
    ).screenshot({
      path: path.join(
        process.env.CASHIER_VALIDATION_DIR,
        "linked-activation.png",
      ),
    });
    report.checks["ui.activation_funding"] = {
      result: "passed",
      externalSavingsAndFdSelectable: true,
      zeroRdNoCustody: true,
      linkedPayoutAccountDoesNotFundPurchase: true,
    };
    report.result =
      Object.values(report.checks).every((x) => x.result === "passed") &&
      !report.errors.length
        ? "passed"
        : "failed";
  } catch (e) {
    report.result = "failed";
    report.failure = safe(e.message);
    if (page)
      try {
        await page.screenshot({
          path: path.join(
            process.env.CASHIER_VALIDATION_DIR,
            "ui-diagnostic.png",
          ),
        });
      } catch (_) {}
  } finally {
    if (browser) await browser.close();
    fs.writeFileSync(
      path.join(process.env.CASHIER_VALIDATION_DIR, "ui.json"),
      JSON.stringify(report, null, 2),
    );
  }
  console.log(JSON.stringify(report));
  if (report.result !== "passed") process.exitCode = 1;
})();
