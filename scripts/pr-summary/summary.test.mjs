import assert from "node:assert/strict";
import { mkdtemp, mkdir, copyFile, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { MARKER, buildModel, collectSuite, fetchGate, main, parseJUnit, render } from "./summary.mjs";

const fixtures = fileURLToPath(new URL("./fixtures/", import.meta.url));
const fixture = (name) => readFile(path.join(fixtures, name), "utf8");

// ---- parseJUnit

test("counts passed and skipped tests and ignores captured output", async () => {
    assert.deepEqual(parseJUnit(await fixture("passed.xml")), { passed: 2, failed: 0, skipped: 1, failures: [], flaky: [] });
});

test("counts failures and errors as failed and keeps their message and trace", async () => {
    const result = parseJUnit(await fixture("failed.xml"));
    assert.equal(result.passed, 1);
    assert.equal(result.failed, 3);
    assert.deepEqual(result.failures.map((failure) => failure.name),
        ["reportsInferredPlaybackAfterLaunch()", "reconnectsAfterATimeout()", "failsWithoutSayingWhy()"]);
    const [assertion, error] = result.failures;
    assert.equal(assertion.className, "dev.andre.homecontrol.adapters.androidtv.AndroidTvSessionTest");
    assert.equal(assertion.message, "org.opentest4j.AssertionFailedError: expected: <PLAYING> but was: <IDLE>");
    assert.match(assertion.trace, /^org\.opentest4j.*\n\tat org\.junit/);
    assert.equal(error.message, "java.lang.IllegalStateException: socket closed");
});

test("a failure without a message or a body still counts and says so", async () => {
    const failure = parseJUnit(await fixture("failed.xml")).failures[2];
    assert.equal(failure.message, "No failure message");
    assert.equal(failure.trace, "");
});

test("a failure with only a body uses its first line as the message", () => {
    const xml = '<testsuite><testcase name="a()" classname="x.Y"><failure>first line\nsecond line</failure></testcase></testsuite>';
    assert.equal(parseJUnit(xml).failures[0].message, "first line");
});

test("an empty suite has no tests", () => {
    assert.deepEqual(parseJUnit('<testsuite name="x" tests="0"/>'),
        { passed: 0, failed: 0, skipped: 0, failures: [], flaky: [] });
});

test("reads suites wrapped in a testsuites element", () => {
    const xml = '<testsuites><testsuite><testcase name="a()" classname="x.Y"/></testsuite>'
        + '<testsuite><testcase name="b()" classname="x.Z"/></testsuite></testsuites>';
    assert.equal(parseJUnit(xml).passed, 2);
});

test("decodes entities in parameterised test names", async () => {
    const xml = '<testsuite><testcase name="opens(String) [&quot;chromium&quot;]" classname="x.Y">'
        + "<failure message=\"m\"/></testcase></testsuite>";
    assert.equal(parseJUnit(xml).failures[0].name, 'opens(String) ["chromium"]');
});

test("decodes numeric references, which Gradle uses for line breaks in messages", () => {
    const xml = '<testsuite><testcase name="a()" classname="x.Y">'
        + '<failure message="first&#10;second&#x9;tabbed"/></testcase></testsuite>';
    assert.equal(parseJUnit(xml).failures[0].message, "first\nsecond\ttabbed");
});

test("reads a result file with thousands of entities and megabytes of captured output", () => {
    const cases = Array.from({ length: 3000 },
        (_, index) => `<testcase name="t${index}(String) [&quot;webkit&quot;] &lt;&amp;&gt;" classname="x.Y"/>`);
    const xml = `<testsuite>${cases.join("")}<system-out><![CDATA[${"log <line> & more\n".repeat(200000)}]]></system-out></testsuite>`;
    assert.equal(parseJUnit(xml).passed, 3000);
});

test("a test that passed on a retry counts as passed and is kept as flaky", async () => {
    const result = parseJUnit(await fixture("flaky.xml"));
    assert.equal(result.passed, 2);
    assert.equal(result.failed, 1);
    assert.deepEqual(result.flaky, [{
        className: "dev.andre.homecontrol.e2e.RailFailureE2eTest",
        name: 'retryRecoversTheRail(String) ["chromium"]',
        message: "org.awaitility.core.ConditionTimeoutException: Condition was not fulfilled within 5 seconds.",
        trace: "org.awaitility.core.ConditionTimeoutException: Condition was not fulfilled within 5 seconds.\n"
            + "\tat org.awaitility.core.ConditionAwaiter.await(ConditionAwaiter.java:167)\n"
            + "\tat dev.andre.homecontrol.e2e.RailFailureE2eTest.retryRecoversTheRail(RailFailureE2eTest.java:35)",
    }]);
});

test("a test that failed its retry too is listed once, as failed", async () => {
    const result = parseJUnit(await fixture("flaky.xml"));
    assert.deepEqual(result.failures.map((failure) => failure.name), ['aFailedRailSaysSo(String) ["webkit"]']);
    assert.match(result.failures[0].trace, /^org\.opentest4j.*\n\tat dev\.andre/);
});

test("a test that failed several attempts before passing is flaky once", () => {
    const xml = '<testsuite><testcase name="a()" classname="x.Y"><flakyFailure message="first"/>'
        + '<flakyFailure message="second"/></testcase></testsuite>';
    const result = parseJUnit(xml);
    assert.equal(result.passed, 1);
    assert.deepEqual(result.flaky.map((entry) => entry.message), ["first"]);
});

test("rejects malformed XML and documents that are not JUnit results", async () => {
    assert.throws(() => parseJUnit(""), /Malformed JUnit XML/);
    assert.throws(() => parseJUnit("<html></html>"), /Malformed JUnit XML/);
    await assert.rejects(async () => parseJUnit(await fixture("truncated.xml")), /Malformed JUnit XML/);
});

// ---- collectSuite

async function directory(t, ...names) {
    const root = await mkdtemp(path.join(tmpdir(), "home-control-summary-"));
    t.after(() => rm(root, { recursive: true, force: true }));
    for (const name of names) await copyFile(path.join(fixtures, name), path.join(root, `TEST-${name}`));
    return root;
}

test("sums every result file in a directory", async (t) => {
    const result = await collectSuite(await directory(t, "passed.xml", "failed.xml"));
    assert.deepEqual({ ...result, failures: result.failures.length },
        { found: true, unreadable: 0, passed: 3, failed: 3, skipped: 1, failures: 3, flaky: [] });
});

test("collects the flaky tests of every result file", async (t) => {
    const result = await collectSuite(await directory(t, "passed.xml", "flaky.xml"));
    assert.equal(result.passed, 4);
    assert.equal(result.flaky.length, 1);
});

test("finds result files in nested directories and ignores other files", async (t) => {
    const root = await directory(t);
    await mkdir(path.join(root, "nested"));
    await copyFile(path.join(fixtures, "passed.xml"), path.join(root, "nested", "TEST-x.xml"));
    await copyFile(path.join(fixtures, "failed.xml"), path.join(root, "nested", "other.xml"));
    const result = await collectSuite(root);
    assert.equal(result.passed, 2);
    assert.equal(result.failed, 0);
});

test("an empty or missing directory has no results", async (t) => {
    const empty = { found: false, unreadable: 0, passed: 0, failed: 0, skipped: 0, failures: [], flaky: [] };
    const root = await directory(t);
    assert.deepEqual(await collectSuite(root), empty);
    assert.deepEqual(await collectSuite(path.join(root, "absent")), empty);
});

test("a truncated result file is counted as unreadable and the others still count", async (t) => {
    const result = await collectSuite(await directory(t, "passed.xml", "truncated.xml"));
    assert.equal(result.found, true);
    assert.equal(result.unreadable, 1);
    assert.equal(result.passed, 2);
});

// ---- fetchGate

const HEAD = "1277414c04bec9054494becf05affdd7db790d53";
const gateOptions = { projectKey: "Yukuhu_home-control", pullRequest: "105", headSha: HEAD, token: "secret" };

function sonar({ sha = HEAD, status = "OK", conditions = [], listStatus = 200, gateStatus = 200 } = {}) {
    const requests = [];
    const fetch = async (url, options) => {
        requests.push({ url, options });
        const list = url.includes("project_pull_requests/list");
        const body = list
            ? { pullRequests: [{ key: "104", commit: { sha: "other" } }, { key: "105", commit: { sha } }] }
            : { projectStatus: { status, conditions } };
        const code = list ? listStatus : gateStatus;
        return { ok: code === 200, status: code, json: async () => body };
    };
    return { fetch, requests };
}

test("reports a passed gate and authenticates with the token", async () => {
    const { fetch, requests } = sonar();
    assert.deepEqual(await fetchGate(gateOptions, fetch), { available: true, passed: true, failedConditions: [] });
    assert.equal(requests[0].url, "https://sonarcloud.io/api/project_pull_requests/list?project=Yukuhu_home-control");
    assert.equal(requests[1].url,
        "https://sonarcloud.io/api/qualitygates/project_status?projectKey=Yukuhu_home-control&pullRequest=105");
    assert.equal(requests[0].options.headers.Authorization, "Bearer secret");
});

test("sends no authorisation header without a token", async () => {
    const { fetch, requests } = sonar();
    await fetchGate({ ...gateOptions, token: "" }, fetch);
    assert.deepEqual(requests[0].options.headers, {});
});

test("reports only the failed conditions of a failed gate", async () => {
    const { fetch } = sonar({ status: "ERROR", conditions: [
        { status: "OK", metricKey: "new_security_rating", comparator: "GT", errorThreshold: "1", actualValue: "1" },
        { status: "ERROR", metricKey: "new_coverage", comparator: "LT", periodIndex: 1, errorThreshold: "80", actualValue: "71.2" },
    ] });
    assert.deepEqual(await fetchGate(gateOptions, fetch), { available: true, passed: false, failedConditions: [
        { metricKey: "new_coverage", comparator: "LT", actualValue: "71.2", errorThreshold: "80" },
    ] });
});

test("an analysis of another commit is unavailable and the gate is not requested", async () => {
    const { fetch, requests } = sonar({ sha: "an-older-commit" });
    assert.deepEqual(await fetchGate(gateOptions, fetch), { available: false });
    assert.equal(requests.length, 1);
});

test("a pull request SonarCloud has never analysed is unavailable", async () => {
    const { fetch } = sonar();
    assert.deepEqual(await fetchGate({ ...gateOptions, pullRequest: "999" }, fetch), { available: false });
});

test("HTTP errors, timeouts, unexpected shapes and unknown statuses are unavailable", async () => {
    assert.deepEqual(await fetchGate(gateOptions, sonar({ listStatus: 401 }).fetch), { available: false });
    assert.deepEqual(await fetchGate(gateOptions, sonar({ gateStatus: 500 }).fetch), { available: false });
    assert.deepEqual(await fetchGate(gateOptions, sonar({ status: "NONE" }).fetch), { available: false });
    assert.deepEqual(await fetchGate(gateOptions,
        async () => ({ ok: true, status: 200, json: async () => ({ unexpected: true }) })), { available: false });
    const never = (url, { signal }) => new Promise((resolve, reject) =>
        signal.addEventListener("abort", () => reject(signal.reason)));
    assert.deepEqual(await fetchGate({ ...gateOptions, timeoutMs: 20 }, never), { available: false });
});

// ---- render

const SONAR_URL = "https://sonarcloud.io/summary/new_code?id=Yukuhu_home-control&pullRequest=105";
const RUN_URL = "https://github.com/Yukuhu/home-control/actions/runs/36307910825";
const noResults = { found: false, unreadable: 0, passed: 0, failed: 0, skipped: 0, failures: [], flaky: [] };

function suite(values = {}) {
    return { found: true, unreadable: 0, passed: 0, failed: 0, skipped: 0, failures: [], flaky: [], ...values };
}

function failures(count, values = {}) {
    return Array.from({ length: count }, (_, index) => ({
        className: "dev.andre.homecontrol.core.ExampleTest", name: `fails${index}()`,
        message: "expected: <1> but was: <2>", trace: "AssertionFailedError\n\tat Example.java:1", ...values,
    }));
}

function model(overrides = {}, results = {}) {
    const result = (key) => results[key] ?? "success";
    const log = (key) => `https://github.com/Yukuhu/home-control/actions/runs/36307910825/job/${key}`;
    return {
        headSha: HEAD, runUrl: RUN_URL, runNumber: 412, runAttempt: 1, durationSeconds: 663, sonarUrl: SONAR_URL,
        gate: { available: true, passed: true, failedConditions: [] },
        checks: [
            { key: "jar", label: "Jar", result: result("jar"), logUrl: log("jar") },
            { key: "test", label: "Unit and integration tests", result: result("test"), logUrl: log("test"),
                suite: suite({ passed: 842, skipped: 3 }) },
            { key: "e2e-chromium", label: "Browser tests (Chromium)", result: result("e2e-chromium"),
                logUrl: log("e2e-chromium"), suite: suite({ passed: 59 }) },
            { key: "e2e-webkit", label: "Browser tests (WebKit)", result: result("e2e-webkit"),
                logUrl: log("e2e-webkit"), suite: suite({ passed: 59 }) },
            { key: "sonar", label: "SonarCloud quality gate", result: result("sonar"), logUrl: log("sonar") },
            { key: "image", label: "Image built from source (amd64)", result: result("image"), logUrl: log("image") },
            { key: "smoke", label: "Image smoke test (amd64, arm64)", result: result("smoke"),
                logUrl: log("smoke") },
            { key: "smoke-bluetooth", label: "Bluetooth image smoke test (amd64, arm64)",
                result: result("smoke-bluetooth"), logUrl: log("smoke-bluetooth") },
            { key: "dependencies", label: "Dependency vulnerabilities", result: result("dependencies"),
                logUrl: log("dependencies") },
            { key: "codeql", label: "Code scan (CodeQL)", result: result("codeql"), logUrl: log("codeql") },
        ],
        ...overrides,
    };
}

function withSuite(base, key, values) {
    return { ...base, checks: base.checks.map((check) => (check.key === key ? { ...check, suite: values } : check)) };
}

test("a green run is the marker, the heading, the commit line and the table", () => {
    assert.equal(render(model()), `${MARKER}
## ✅ CI passed
\` 1277414 \` · [run #412](${RUN_URL}) · 11m 3s

| Check | Result |
|---|---|
| Jar | ✅ |
| Unit and integration tests | ✅ 842 passed, 3 skipped |
| Browser tests (Chromium) | ✅ 59 passed |
| Browser tests (WebKit) | ✅ 59 passed |
| SonarCloud quality gate | ✅ passed · [details](${SONAR_URL}) |
| Image built from source (amd64) | ✅ |
| Image smoke test (amd64, arm64) | ✅ |
| Bluetooth image smoke test (amd64, arm64) | ✅ |
| Dependency vulnerabilities | ✅ |
| Code scan (CodeQL) | ✅ |
`);
});

test("a change to the documentation alone passes without any check having run", () => {
    const skipped = Object.fromEntries(model().checks.map((check) => [check.key, "skipped"]));
    const comment = render(model({ gate: null, documentationOnly: true }, skipped));
    assert.match(comment, /^## ✅ CI passed$/m);
    assert.ok(comment.includes("\n\nOnly documentation changed, so nothing was built or tested.\n\n| Check | Result |"));
    assert.match(comment, /\| Unit and integration tests \| ⏭️ not run \|/);
    assert.match(comment, /\| SonarCloud quality gate \| ⏭️ not run \|/);
});

test("a failed check fails a change to the documentation like any other", () => {
    const skipped = Object.fromEntries(model().checks.map((check) => [check.key, "skipped"]));
    const comment = render(model({ gate: null, documentationOnly: true }, { ...skipped, jar: "failure" }));
    assert.match(comment, /^## ❌ CI failed$/m);
});

test("checks that did not run fail a change to the code", () => {
    assert.match(render(model({ gate: null }, { "smoke-bluetooth": "skipped" })), /^## ❌ CI failed$/m);
});

test("the marker is the first line so the comment can be found again", () => {
    assert.ok(render(model({}, { test: "failure" })).startsWith(`${MARKER}\n`));
});

test("a rerun names its attempt, and short runs show seconds only", () => {
    const comment = render(model({ runAttempt: 2, durationSeconds: 42 }));
    assert.match(comment, /\[run #412, attempt 2\]\(.*\) · 42s\n/);
});

test("failed tests are listed with class, name, message and a collapsed trace", () => {
    const base = model({ gate: null }, { test: "failure", sonar: "skipped" });
    const comment = render(withSuite(base, "test", suite({ passed: 840, failed: 2, skipped: 3, failures: failures(2) })));
    assert.match(comment, /^## ❌ CI failed$/m);
    assert.match(comment, /\| Unit and integration tests \| ❌ 2 failed, 840 passed, 3 skipped \|/);
    assert.match(comment, /\| SonarCloud quality gate \| ⏭️ not run, because tests failed \|/);
    assert.ok(comment.includes("### Failed tests\n\n#### Unit and integration tests\n\n"
        + "**` ExampleTest `** › ` fails0() `\n\n"
        + "```text\nexpected: <1> but was: <2>\n```\n\n"
        + "<details><summary>Stack trace</summary>\n\n```text\nAssertionFailedError\n\tat Example.java:1\n```\n\n</details>"));
    assert.ok(!comment.includes("### Quality gate"));
});

test("a failed gate lists its conditions with value and threshold", () => {
    const gate = { available: true, passed: false, failedConditions: [
        { metricKey: "new_coverage", comparator: "LT", actualValue: "71.2", errorThreshold: "80" },
        { metricKey: "new_duplicated_lines_density", comparator: "GT", actualValue: "4.5", errorThreshold: "3" },
        { metricKey: "new_reliability_rating", comparator: "GT", actualValue: "3", errorThreshold: "1" },
        { metricKey: "new_maintainability_rating", comparator: "GT", actualValue: "4", errorThreshold: "2" },
        { metricKey: "new_violations", comparator: "GT", actualValue: "3", errorThreshold: "0" },
        { metricKey: "some_new_metric", comparator: "GT", actualValue: "7", errorThreshold: "5" },
        { metricKey: "odd_metric", comparator: "GT", actualValue: "<b>@x", errorThreshold: "5" },
    ] };
    const comment = render(model({ gate }, { sonar: "failure" }));
    assert.match(comment, /\| SonarCloud quality gate \| ❌ failed · \[details\]\(/);
    assert.ok(comment.includes(`### Quality gate

- Coverage on new code: 71.2% (needs ≥ 80%)
- Duplicated lines on new code: 4.5% (needs ≤ 3%)
- Reliability rating on new code: C (needs A)
- Maintainability rating on new code: D (needs B or better)
- New issues: 3 (needs ≤ 0)
- \` some_new_metric \`: 7 (needs ≤ 5)
- \` odd_metric \`: \` <b>@x \` (threshold \` 5 \`)

[Analysis on SonarCloud](${SONAR_URL})
`));
});

test("unavailable gate details fall back to the job result and links", () => {
    const gate = { available: false };
    assert.match(render(model({ gate })),
        /\| SonarCloud quality gate \| ✅ passed · details unavailable · \[SonarCloud\]\([^)]*\) \|/);
    const failed = render(model({ gate }, { sonar: "failure" }));
    assert.match(failed,
        /\| SonarCloud quality gate \| ❌ failed · details unavailable · \[SonarCloud\]\([^)]*\) · \[job log\]\([^)]*\/job\/sonar\) \|/);
    assert.ok(!failed.includes("### Quality gate"));
});

test("a sonar job that failed with a green gate is reported as a job failure", () => {
    const comment = render(model({}, { sonar: "failure" }));
    assert.match(comment, /\| SonarCloud quality gate \| ❌ job failed, gate passed · \[job log\]\(/);
    assert.ok(!comment.includes("### Quality gate"));
});

test("a skipped sonar job without a failed suite is simply not run", () => {
    const comment = render(model({ gate: null }, { image: "failure", sonar: "skipped" }));
    assert.match(comment, /\| SonarCloud quality gate \| ⏭️ not run \|/);
});

test("failed, cancelled and skipped jobs without tests link to their log or say not run", () => {
    const comment = render(model({}, { smoke: "failure", "smoke-bluetooth": "skipped", image: "cancelled" }));
    assert.match(comment, /^## ❌ CI failed$/m);
    assert.match(comment, /\| Image smoke test \(amd64, arm64\) \| ❌ \[job log\]\([^)]*\/job\/smoke\) \|/);
    assert.match(comment, /\| Bluetooth image smoke test \(amd64, arm64\) \| ⏭️ not run \|/);
    assert.match(comment, /\| Image built from source \(amd64\) \| ❌ cancelled · \[job log\]\([^)]*\/job\/image\) \|/);
});

test("a cancelled suite job and a cancelled sonar job both read cancelled with a log link", () => {
    const comment = render(model({ gate: null }, { test: "cancelled", sonar: "cancelled" }));
    assert.match(comment, /^## ❌ CI failed$/m);
    assert.match(comment, /\| Unit and integration tests \| ❌ cancelled · \[job log\]\([^)]*\/job\/test\) \|/);
    assert.match(comment, /\| SonarCloud quality gate \| ❌ cancelled · \[job log\]\([^)]*\/job\/sonar\) \|/);
});

test("a missing log link degrades to plain text", () => {
    const base = model({}, { image: "failure" });
    const comment = render({ ...base, checks: base.checks.map((check) => ({ ...check, logUrl: undefined })) });
    assert.match(comment, /\| Image built from source \(amd64\) \| ❌ job log \|/);
});

test("a suite job that failed without results failed before tests ran", () => {
    const comment = render(withSuite(model({ gate: null }, { test: "failure", sonar: "skipped" }), "test", noResults));
    assert.match(comment, /\| Unit and integration tests \| ❌ failed before tests ran · \[job log\]\([^)]*\/job\/test\) \|/);
    assert.match(comment, /\| SonarCloud quality gate \| ⏭️ not run, because an earlier job failed \|/);
});

test("a suite job that succeeded without results shows no counts", () => {
    assert.match(render(withSuite(model(), "e2e-webkit", noResults)), /\| Browser tests \(WebKit\) \| ✅ \|/);
});

test("a suite job that failed although every test passed does not look green", () => {
    const comment = render(model({ gate: null }, { test: "failure", sonar: "skipped" }));
    assert.match(comment,
        /\| Unit and integration tests \| ❌ 842 passed, 3 skipped, but the job failed · \[job log\]\(/);
    assert.match(comment, /\| SonarCloud quality gate \| ⏭️ not run, because an earlier job failed \|/);
});

test("unreadable result files are mentioned in the row", () => {
    const comment = render(withSuite(model({ gate: null }, { test: "failure", sonar: "skipped" }), "test",
        suite({ passed: 5, unreadable: 1 })));
    assert.match(comment, /❌ 5 passed, 1 result file unreadable, but the job failed/);
});

test("only the first ten failures are listed", () => {
    const base = model({ gate: null }, { test: "failure", sonar: "skipped" });
    const comment = render(withSuite(base, "test", suite({ failed: 24, failures: failures(24) })));
    assert.ok(comment.includes("` fails9() `"));
    assert.ok(!comment.includes("` fails10() `"));
    assert.ok(comment.includes(`…and 14 more · [full run](${RUN_URL})`));
});

test("failures of both suites are grouped under their own sub-heading", () => {
    let base = model({ gate: null }, { test: "failure", "e2e-webkit": "failure", sonar: "skipped" });
    base = withSuite(base, "test", suite({ failed: 1, failures: failures(1, { name: "unit()" }) }));
    base = withSuite(base, "e2e-webkit", suite({ failed: 1, failures: failures(1, { name: 'opens(String) ["webkit"]' }) }));
    const comment = render(base);
    assert.ok(comment.includes("#### Unit and integration tests"));
    assert.ok(comment.includes("#### Browser tests (WebKit)"));
    const unitHeading = comment.indexOf("#### Unit and integration tests");
    const browserHeading = comment.indexOf("#### Browser tests (WebKit)");
    const unitEntry = comment.indexOf("` unit() `");
    const browserEntry = comment.indexOf('` opens(String) ["webkit"] `');
    assert.ok(unitHeading < unitEntry && unitEntry < browserHeading);
    assert.ok(browserHeading < browserEntry);
});

test("more failures than the limit in one suite do not hide the other suite's failures", () => {
    let base = model({ gate: null }, { test: "failure", "e2e-webkit": "failure", sonar: "skipped" });
    base = withSuite(base, "test", suite({ failed: 12, failures: failures(12) }));
    base = withSuite(base, "e2e-webkit",
        suite({ failed: 3, failures: failures(3, { className: "dev.andre.homecontrol.e2e.BrowserTest" }) }));
    const comment = render(base);
    assert.ok(comment.includes("` fails9() `"));
    assert.ok(!comment.includes("` fails10() `"));
    assert.ok(comment.includes(`…and 2 more · [full run](${RUN_URL})`));
    assert.ok(comment.includes("**` BrowserTest `** › ` fails0() `"));
    assert.ok(comment.includes("**` BrowserTest `** › ` fails1() `"));
    assert.ok(comment.includes("**` BrowserTest `** › ` fails2() `"));
    assert.equal((comment.match(/…and/g) ?? []).length, 1);
});

test("tests that passed on a retry keep the run green and are listed with what failed first", () => {
    const flaky = failures(1, { className: "dev.andre.homecontrol.e2e.RailFailureE2eTest",
        name: 'retryRecoversTheRail(String) ["webkit"]', message: "Condition was not fulfilled" });
    const comment = render(withSuite(model(), "e2e-webkit", suite({ passed: 96, flaky })));
    assert.match(comment, /^## ✅ CI passed$/m);
    assert.match(comment, /\| Browser tests \(WebKit\) \| ⚠️ 96 passed, 1 of them only on a retry \|/);
    assert.ok(comment.includes("### Passed only on a retry\n\n#### Browser tests (WebKit)\n\n"
        + '**` RailFailureE2eTest `** › ` retryRecoversTheRail(String) ["webkit"] `\n\n'
        + "```text\nCondition was not fulfilled\n```\n\n<details><summary>Stack trace</summary>"));
    assert.ok(!comment.includes("### Failed tests"));
});

test("a failed run lists its flaky tests after its failed ones", () => {
    const base = model({ gate: null }, { "e2e-webkit": "failure", sonar: "skipped" });
    const comment = render(withSuite(base, "e2e-webkit", suite({ passed: 95, failed: 1,
        failures: failures(1, { name: "broken()" }), flaky: failures(2, { name: "unsteady()" }) })));
    assert.match(comment, /\| Browser tests \(WebKit\) \| ❌ 1 failed, 95 passed, 2 of them only on a retry \|/);
    assert.ok(comment.indexOf("### Failed tests") < comment.indexOf("` broken() `"));
    assert.ok(comment.indexOf("` broken() `") < comment.indexOf("### Passed only on a retry"));
    assert.ok(comment.indexOf("### Passed only on a retry") < comment.indexOf("` unsteady() `"));
});

test("only the first ten flaky tests are listed", () => {
    const comment = render(withSuite(model(), "e2e-webkit", suite({ passed: 96, flaky: failures(12) })));
    assert.ok(comment.includes("` fails9() `"));
    assert.ok(!comment.includes("` fails10() `"));
    assert.ok(comment.includes(`…and 2 more · [full run](${RUN_URL})`));
});

test("a check without failures gets no sub-heading", () => {
    const base = model({ gate: null }, { test: "failure", sonar: "skipped" });
    const comment = render(withSuite(base, "test", suite({ failed: 1, failures: failures(1) })));
    assert.ok(comment.includes("#### Unit and integration tests"));
    assert.ok(!comment.includes("#### Browser tests"));
});

test("long messages and traces are cut", () => {
    const trace = Array.from({ length: 45 }, (_, index) => `\tat line${index}`).join("\n");
    const base = model({ gate: null }, { test: "failure", sonar: "skipped" });
    const comment = render(withSuite(base, "test",
        suite({ failed: 1, failures: failures(1, { message: "m".repeat(400), trace }) })));
    assert.ok(comment.includes(`\n${"m".repeat(299)}…\n`));
    assert.ok(comment.includes("\tat line29\n… 15 more lines\n"));
    assert.ok(!comment.includes("line30"));
});

test("an oversized comment drops its traces, then failures, until it fits", () => {
    const base = model({ gate: null }, { test: "failure", sonar: "skipped" });
    const wide = "x".repeat(8000);
    const traces = Array.from({ length: 30 }, () => wide).join("\n");
    const withoutTraces = render(withSuite(base, "test",
        suite({ failed: 10, failures: failures(10, { trace: traces }) })));
    assert.ok(withoutTraces.length <= 60000);
    assert.ok(!withoutTraces.includes("Stack trace"));
    assert.ok(withoutTraces.includes("` fails9() `"));

    const names = render(withSuite(base, "test",
        suite({ failed: 10, failures: failures(10, { trace: "" }).map((entry) => ({ ...entry, name: "n".repeat(9000) })) })));
    assert.ok(names.length <= 60000);
    assert.match(names, /…and [4-9] more/);
});

test("hostile test output cannot leave its code spans and blocks", async () => {
    const hostile = parseJUnit(await fixture("hostile.xml"));
    const base = model({ gate: null }, { test: "failure", sonar: "skipped" });
    const comment = render(withSuite(base, "test", suite({ failed: 1, failures: hostile.failures })));
    assert.ok(comment.includes("**` <img src=x>HostileTest `** › ``` a`b``c() @Yukuhu ```"));
    // The message contains a three-backtick run and the trace a four-backtick run.
    assert.ok(comment.includes("\n````text\n```\n</details> @Yukuhu **bold** <script>alert(1)</script>\n````\n"));
    assert.ok(comment.includes("\n`````text\nfirst\n````\n</details> @Yukuhu [link](https://example.com)\n`````\n"));
    // Outside code, only our own markup remains.
    const outside = comment.replace(/(`{3,})text\n[\s\S]*?\n\1\n/g, "").replace(/(`+) .*? \1/g, "");
    assert.ok(!outside.includes("@"));
    assert.ok(!outside.includes("<script"));
    assert.equal(outside.match(/<\/details>/g).length, 1);
});

// ---- buildModel and main

const environment = {
    NEEDS_JSON: JSON.stringify({
        "doc-links": { result: "success", outputs: {} }, checksums: { result: "success", outputs: {} },
        test: { result: "failure", outputs: {} }, "e2e-chromium": { result: "success", outputs: {} },
        "e2e-firefox": { result: "success", outputs: {} }, "e2e-webkit": { result: "success", outputs: {} },
        sonar: { result: "skipped", outputs: {} }, image: { result: "success", outputs: {} },
        jar: { result: "success", outputs: {} },
        smoke: { result: "success", outputs: {} }, "smoke-bluetooth": { result: "success", outputs: {} },
        "dependency-graph": { result: "success", outputs: {} },
        "dependency-submission": { result: "success", outputs: {} },
        dependencies: { result: "success", outputs: {} }, codeql: { result: "success", outputs: {} },
    }),
    JOBS_JSON: JSON.stringify([
        { name: "Build and test", html_url: "https://example.test/job/1", conclusion: "failure" },
        { name: "Smoke-test the Bluetooth image on amd64", html_url: "https://example.test/job/5", conclusion: "success" },
        { name: "Smoke-test the Bluetooth image on arm64", html_url: "https://example.test/job/6", conclusion: "failure" },
        { name: "Smoke-test the image on amd64", html_url: "https://example.test/job/7", conclusion: "success" },
        { name: "Smoke-test the image on arm64", html_url: "https://example.test/job/8", conclusion: "success" },
        { name: "Scan the code (actions)", html_url: "https://example.test/job/9", conclusion: "success" },
        { name: "Scan the code (java-kotlin)", html_url: "https://example.test/job/10", conclusion: "failure" },
    ]),
    HEAD_SHA: HEAD, PR_NUMBER: "105", RUN_URL, RUN_NUMBER: "413", RUN_ATTEMPT: "2",
    RUN_STARTED_AT: "2026-09-27T08:59:06Z", SONAR_PROJECT_KEY: "Yukuhu_home-control",
};

test("a failed checksum gate is reported while downstream build jobs are skipped", () => {
    const needs = Object.fromEntries(Object.keys(JSON.parse(environment.NEEDS_JSON))
        .map((key) => [key, { result: "skipped", outputs: {} }]));
    needs.checksums = { result: "failure", outputs: {} };
    const env = { ...environment, NEEDS_JSON: JSON.stringify(needs), JOBS_JSON: JSON.stringify([
        { name: "Verify dependency checksums", html_url: "https://example.test/job/checksums", conclusion: "failure" },
    ]) };
    const built = buildModel({ env, suites: {}, gate: null, now: 0 });
    const comment = render(built);
    assert.match(comment, /CI failed/);
    assert.match(comment, /Dependency checksums.*❌.*https:\/\/example\.test\/job\/checksums/);
    assert.match(comment, /Unit and integration tests.*⏭️ not run/);
});

test("a broken link in a documentation-only pull request is reported", () => {
    const needs = Object.fromEntries(Object.keys(JSON.parse(environment.NEEDS_JSON))
        .map((key) => [key, { result: "skipped", outputs: {} }]));
    needs["doc-links"] = { result: "failure", outputs: {} };
    const env = { ...environment, CODE_CHANGED: "false", NEEDS_JSON: JSON.stringify(needs),
        JOBS_JSON: JSON.stringify([
            { name: "Check the documentation's links", html_url: "https://example.test/job/links", conclusion: "failure" },
        ]) };
    const comment = render(buildModel({ env, suites: {}, gate: null, now: 0 }));
    assert.match(comment, /CI failed/);
    assert.match(comment, /Documentation links.*❌.*https:\/\/example\.test\/job\/links/);
});

test("the model is built from the needs context, the job list and the environment", () => {
    const suites = { test: suite({ failed: 1 }), "e2e-chromium": suite({ passed: 59 }),
        "e2e-firefox": suite({ passed: 57 }), "e2e-webkit": suite({ passed: 59 }) };
    const built = buildModel({ env: environment, suites, gate: null, now: Date.parse("2026-09-27T09:08:46Z") });
    assert.equal(built.headSha, HEAD);
    assert.equal(built.runNumber, 413);
    assert.equal(built.runAttempt, 2);
    assert.equal(built.documentationOnly, false);
    assert.equal(buildModel({ env: { ...environment, CODE_CHANGED: "true" }, suites, gate: null, now: 0 })
        .documentationOnly, false);
    assert.equal(buildModel({ env: { ...environment, CODE_CHANGED: "false" }, suites, gate: null, now: 0 })
        .documentationOnly, true);
    assert.equal(built.durationSeconds, 580);
    assert.equal(built.sonarUrl, SONAR_URL);
    assert.deepEqual(built.checks.map((check) => [check.key, check.result]), [
        ["doc-links", "success"], ["checksums", "success"],
        ["jar", "success"], ["test", "failure"], ["e2e-chromium", "success"], ["e2e-firefox", "success"],
        ["e2e-webkit", "success"], ["sonar", "skipped"], ["image", "success"],
        ["smoke", "success"], ["smoke-bluetooth", "success"], ["dependency-graph", "success"],
        ["dependency-submission", "success"], ["dependencies", "success"], ["codeql", "success"],
    ]);
    const check = (key) => built.checks.find((entry) => entry.key === key);
    assert.equal(check("test").logUrl, "https://example.test/job/1");
    assert.equal(check("e2e-chromium").logUrl, undefined);
    assert.equal(check("test").suite, suites.test);
    assert.equal(check("e2e-firefox").suite, suites["e2e-firefox"]);
    assert.equal(check("e2e-webkit").suite, suites["e2e-webkit"]);
    assert.equal(check("sonar").suite, undefined);
});

test("a job that runs once per architecture links to the log of the one that failed", () => {
    const suites = { test: suite(), "e2e-chromium": suite(), "e2e-webkit": suite() };
    const built = buildModel({ env: environment, suites, gate: null, now: 0 });
    const check = (key) => built.checks.find((entry) => entry.key === key);
    assert.equal(check("smoke-bluetooth").logUrl, "https://example.test/job/6");
    // Without a failure the first one serves, and the Bluetooth jobs are never mistaken for these.
    assert.equal(check("smoke").logUrl, "https://example.test/job/7");
    assert.equal(check("codeql").logUrl, "https://example.test/job/10");
});

test("a job list without conclusions still yields log links", () => {
    const env = { ...environment, JOBS_JSON: JSON.stringify([
        { name: "Smoke-test the image on arm64", html_url: "https://example.test/job/8" },
    ]) };
    const built = buildModel({ env, suites: { test: suite(), "e2e-chromium": suite(), "e2e-webkit": suite() }, gate: null, now: 0 });
    assert.equal(built.checks.find((entry) => entry.key === "smoke").logUrl, "https://example.test/job/8");
});

test("a job missing from the needs context counts as not run, and a missing start time as zero", () => {
    const env = { ...environment, NEEDS_JSON: "{}", JOBS_JSON: "", RUN_STARTED_AT: "", RUN_ATTEMPT: "" };
    const built = buildModel({ env, suites: { test: noResults, "e2e-chromium": noResults, "e2e-webkit": noResults }, gate: null, now: 0 });
    assert.ok(built.checks.every((check) => check.result === "skipped"));
    assert.equal(built.durationSeconds, 0);
    assert.equal(built.runAttempt, 1);
});

test("a vulnerable dependency fails the run and links to the log of its job", () => {
    const env = {
        ...environment,
        NEEDS_JSON: JSON.stringify({
            test: { result: "success" }, "e2e-chromium": { result: "success" },
            "e2e-webkit": { result: "success" }, sonar: { result: "success" },
            jar: { result: "success" }, image: { result: "success" }, smoke: { result: "success" },
            "smoke-bluetooth": { result: "success" }, dependencies: { result: "failure" },
            codeql: { result: "success" },
        }),
        JOBS_JSON: JSON.stringify([{ name: "Dependency vulnerabilities", html_url: "https://example.test/job/7" }]),
    };
    const suites = { test: suite({ passed: 842 }), "e2e-chromium": suite({ passed: 59 }),
        "e2e-webkit": suite({ passed: 59 }) };
    const gate = { available: true, passed: true, failedConditions: [] };
    const comment = render(buildModel({ env, suites, gate, now: Date.parse("2026-09-27T09:08:46Z") }));
    assert.match(comment, /^## ❌ CI failed$/m);
    assert.match(comment, /\| Dependency vulnerabilities \| ❌ \[job log\]\(https:\/\/example\.test\/job\/7\) \|/);
});

test("a dependency graph that could not be submitted shows, although the review after it did not run", () => {
    const needs = { ...JSON.parse(environment.NEEDS_JSON), "dependency-submission": { result: "failure" },
        dependencies: { result: "skipped" } };
    const jobs = [{ name: "Generate the dependency graph", html_url: "https://example.test/job/11" },
        { name: "Submit the dependency graph", html_url: "https://example.test/job/12" }];
    const env = { ...environment, NEEDS_JSON: JSON.stringify(needs), JOBS_JSON: JSON.stringify(jobs) };
    const suites = { test: suite(), "e2e-chromium": suite(), "e2e-firefox": suite(), "e2e-webkit": suite() };
    const comment = render(buildModel({ env, suites, gate: null, now: 0 }));
    assert.match(comment, /\| Dependency graph \| ✅ \|/);
    assert.match(comment, /\| Dependency graph submission \| ❌ \[job log\]\(https:\/\/example\.test\/job\/12\) \|/);
    assert.match(comment, /\| Dependency vulnerabilities \| ⏭️ not run \|/);
});

test("main writes the comment and asks SonarCloud only when the sonar job ran", async (t) => {
    const root = await directory(t, "failed.xml");
    const firefox = await directory(t, "passed.xml");
    const webkit = await directory(t, "passed.xml");
    const env = { ...environment, JUNIT_TEST_DIR: root, JUNIT_E2E_CHROMIUM_DIR: path.join(root, "absent"),
        JUNIT_E2E_FIREFOX_DIR: firefox, JUNIT_E2E_WEBKIT_DIR: webkit, SUMMARY_FILE: path.join(root, "summary.md"),
        SONAR_TOKEN: "secret" };
    let requests = 0;
    const fetch = async (url) => {
        requests++;
        return { ok: true, status: 200, json: async () => (url.includes("list")
            ? { pullRequests: [{ key: "105", commit: { sha: HEAD } }] }
            : { projectStatus: { status: "OK", conditions: [] } }) };
    };
    await main(env, fetch);
    assert.equal(requests, 0);
    const skipped = await readFile(env.SUMMARY_FILE, "utf8");
    assert.match(skipped, /\| Unit and integration tests \| ❌ 3 failed, 1 passed \|/);
    assert.match(skipped, /\| Browser tests \(Chromium\) \| ✅ \|/);
    assert.match(skipped, /\| Browser tests \(Firefox\) \| ✅ 2 passed, 1 skipped \|/);
    assert.match(skipped, /\| Browser tests \(WebKit\) \| ✅ 2 passed, 1 skipped \|/);
    assert.match(skipped, /⏭️ not run, because tests failed/);

    const needs = { ...JSON.parse(env.NEEDS_JSON), test: { result: "success" }, sonar: { result: "success" } };
    await main({ ...env, NEEDS_JSON: JSON.stringify(needs), JUNIT_TEST_DIR: path.join(root, "absent") }, fetch);
    assert.equal(requests, 2);
    assert.match(await readFile(env.SUMMARY_FILE, "utf8"), /^## ✅ CI passed$/m);
});

for (const state of ["ready", "committed", "superseded"]) {
    test(`checksum update ${state} reports progress without claiming CI passed`, () => {
        const needs = Object.fromEntries(Object.keys(JSON.parse(environment.NEEDS_JSON))
            .map((key) => [key, { result: "skipped", outputs: {} }]));
        needs.checksums = { result: "success", outputs: { state: "candidate" } };
        needs["checksum-update"] = { result: "success", outputs: { state, commit_sha: HEAD } };
        const model = buildModel({ env: { ...environment, NEEDS_JSON: JSON.stringify(needs) }, suites: {}, gate: null, now: 0 });
        const comment = render(model);
        assert.match(comment, /Updating dependency checksums/);
        assert.doesNotMatch(comment, /CI passed|download.*artifact/i);
        if (state === "committed") assert.match(comment, /Committed verified checksums/);
        if (state === "superseded") assert.match(comment, /PR changed/);
    });
}

test("a checksum publication failure stays red with the publisher log", () => {
    const needs = JSON.parse(environment.NEEDS_JSON);
    needs.checksums = { result: "success", outputs: { state: "candidate" } };
    needs["checksum-update"] = { result: "failure", outputs: {} };
    const model = buildModel({ env: { ...environment, NEEDS_JSON: JSON.stringify(needs), JOBS_JSON: JSON.stringify([
        { name: "Update dependency checksums", html_url: "https://example.test/publisher", conclusion: "failure" },
    ]) }, suites: {}, gate: null, now: 0 });
    const comment = render(model);
    assert.match(comment, /CI failed/);
    assert.match(comment, /Update dependency checksums.*❌.*https:\/\/example.test\/publisher/);
});
