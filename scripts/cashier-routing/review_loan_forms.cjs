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
let failRecoveryLookup = false;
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
    "mifosx-loan-cashier-notice",
    (e) => e.textContent,
  );
  if (
    !text.includes(fixture.tag + "bank") ||
    (await page.$("mifosx-loan-cashier-notice mat-select"))
  )
    throw Error("Bank notice/picker incorrect: " + text);
  await (
    await page.$("mifosx-loan-cashier-notice")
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
    await page.$("mifosx-loan-cashier-notice")
  ).screenshot({
    path: process.env.CASHIER_VALIDATION_DIR + "/" + name + "-cash.png",
  });
  await page.$eval("mifosx-loan-cashier-notice mat-select .mat-mdc-select-trigger",e=>e.click());
  await option(new RegExp(fixture.tag));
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
    page.on("response",r=>{if(r.status()>=400 && !(failRecoveryLookup && new URL(r.url()).pathname.endsWith("/recovery-cashier-session-options")))report.errors.push({path:new URL(r.url()).pathname,status:r.status()});});
    await page.setRequestInterception(true);
    page.on("request", (req) => {
      const u = new URL(req.url()),
        i = u.pathname.indexOf("/api/v1");
      if (i >= 0) {
        if (!["localhost", "127.0.0.1"].includes(u.hostname))
          return req.abort();
        if (failRecoveryLookup && u.pathname.endsWith("/recovery-cashier-session-options")) return req.respond({status:500,contentType:"application/json",body:"{}"});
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
    if (!id.ui_refund_loan || !id.ui_recovery_loan) throw Error("Native settlement UI fixtures missing");
    const refund=`clients/${id.client}/loans-accounts/${id.ui_refund_loan}/actions/Credit%20Balance%20Refund`;
    const recovery=`clients/${id.client}/loans-accounts/${id.ui_recovery_loan}/actions/Recovery%20Payment`;
    await flow("loan_refund",refund);
    await flow("recovery_session_routing",recovery);
    const route = async () => {
      await page.goto("about:blank");
      await page.goto("http://localhost:4200/#/"+recovery,{waitUntil:"networkidle2",timeout:60000});
      await page.waitForSelector("mifosx-recovery-repayment");
    };
    const submitVisible=()=>page.$eval("mifosx-recovery-repayment",el=>Array.from(el.querySelectorAll("button")).some(b=>b.type==="submit"));
    const permissions=async (grant)=>{
      await page.evaluate(grant=>{
        for(const store of [sessionStorage,localStorage]) {
          const raw=store.getItem("mifosXCredentials");if(!raw)continue;
          const c=JSON.parse(raw);c.permissions=["ALL_FUNCTIONS_READ",grant];store.setItem("mifosXCredentials",JSON.stringify(c));
        }
      },grant);
      await route();
    };
    await permissions("RECOVERYPAYMENT_LOAN");
    if(!await submitVisible())throw Error("Recovery permission did not expose native recovery submit");
    await permissions("REPAYMENT_LOAN");
    if(await submitVisible())throw Error("Repayment permission incorrectly exposes recovery submit");
    report.checks["ui.recovery_permission_scope"]={result:"passed",recoveryGrantShowsSubmit:true,repaymentGrantDoesNot:true,scope:"UI visibility using limited stored permissions; server remains authenticated as synthetic-test administrator"};
    await permissions("ALL_FUNCTIONS");
    failRecoveryLookup=true;
    await route();
    await page.waitForSelector('mifosx-loan-cashier-notice [role="alert"]');
    if(await page.$('mifosx-loan-cashier-notice [role="status"]'))throw Error("Failed lookup incorrectly displays the no-session continuation");
    if(!await page.$eval("mifosx-recovery-repayment",el=>Array.from(el.querySelectorAll("button")).find(b=>b.type==="submit")?.disabled))throw Error("Lookup failure did not block recovery confirmation");
    if(await page.$("mifosx-loan-cashier-notice mat-select"))throw Error("Failed lookup unexpectedly allowed session selection");
    report.checks["ui.recovery_lookup_failure"]={result:"passed",failedLookupBlocksConfirmation:true};
    await page.screenshot({path:process.env.CASHIER_VALIDATION_DIR+"/recovery-lookup-failure.png"});
    if(id.share_ui) {
      failRecoveryLookup=false;
      await page.goto("about:blank");
      await page.goto(`http://localhost:4200/#/clients/${id.client}/shares-accounts/${id.share_ui}/actions/Redeem%20Shares`,{waitUntil:"networkidle2",timeout:60000});
      await page.waitForSelector("mifosx-redeem-shares section a");
      if(await page.$("mifosx-redeem-shares mifosx-loan-cashier-notice") || await page.$("mifosx-redeem-shares mifosx-payment-method-field"))throw Error("Share redemption exposes an external payment instruction");
      const href=await page.$eval("mifosx-redeem-shares section a",e=>e.getAttribute("href"));
      if(!href.includes("/savings-accounts/"+id.share_ui_savings+"/general"))throw Error("Wrong share payout savings destination");
      await page.screenshot({path:process.env.CASHIER_VALIDATION_DIR+"/share-redemption-savings.png"});
      await page.goto("about:blank");
      await page.goto(`http://localhost:4200/#/clients/${id.client}/shares-accounts/${id.share_ui}/transactions`,{waitUntil:"networkidle2",timeout:60000});
      await page.waitForSelector(`a[href*="/savings-accounts/${id.share_ui_savings}/transactions/${id.share_ui_credit}"]`);
      report.checks["ui.share_redemption_source"]={result:"passed",savingsDestination:id.share_ui_savings,noCashierOrBankInstruction:true};
    }
    report.result="passed";
  } catch(e) {
    report.result="failed";report.failure=safe(e.message);report.url=page?.url();
    if(page){await page.screenshot({path:process.env.CASHIER_VALIDATION_DIR+"/loan-ui-failure.png"});report.visibleText=await page.$eval("body",e=>e.innerText.slice(-2500));}process.exitCode=1;
  } finally {
    const previous=process.env.CASHIER_VALIDATION_DIR+"/loan-ui.json";
    if(fs.existsSync(previous))fs.copyFileSync(previous,process.env.CASHIER_VALIDATION_DIR+"/loan-ui-previous-"+Date.now()+".json");
    fs.writeFileSync(process.env.CASHIER_VALIDATION_DIR+"/loan-ui.json",JSON.stringify(report,null,2)+"\n");
    if(browser)await browser.close();
  }
})();
