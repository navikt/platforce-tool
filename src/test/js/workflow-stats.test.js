const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { resolve } = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

function element(tag = "div") {
    return {
        tag, children: [], attributes: {}, style: {}, textContent: "", value: "", disabled: false,
        append(...children) { this.children.push(...children); },
        appendChild(child) { this.children.push(child); return child; },
        replaceChildren(...children) { this.children = children; },
        setAttribute(name, value) { this.attributes[name] = value; }
    };
}

function text(node) {
    return [node.textContent, ...node.children.map(text)].join(" ");
}

function app(fetch) {
    const elements = new Map();
    const get = id => {
        if (!elements.has(id)) elements.set(id, element());
        return elements.get(id);
    };
    get("workflowStatsDays").value = "14";
    get("workflowStatsTab").style.display = "block";
    const timers = [];
    const context = vm.createContext({
        document: { createElement: element, getElementById: get },
        console: { error() {} },
        setTimeout: (callback, delay) => { timers.push(delay); return timers.length; },
        clearTimeout: () => {},
        fetch
    });
    for (const file of ["deployments.js", "workflow-stats.js"]) {
        vm.runInContext(readFileSync(resolve(__dirname, "../../main/resources/gui/js", file), "utf8"), context);
    }
    return { context, get, timers };
}

const summary = (count, medianSeconds, p90Seconds) => ({ count, medianSeconds, p90Seconds });
const collector = (overrides = {}) => ({
    running: false, repositoriesTotal: 2, repositoriesDone: 2, runsCollected: 5, failures: [], ...overrides
});
const workflow = (file, median) => ({
    workflowFile: file, workflowName: "Deploy", runs: 4, successes: 3, failures: 1,
    duration: summary(3, median, median * 2), queue: summary(8, 5, 40),
    daily: [
        { day: "2026-12-05", runs: 0, failures: 0, medianSeconds: null },
        { day: "2026-12-06", runs: 4, failures: 1, medianSeconds: median }
    ],
    jobs: [{ name: "build", runs: 4, duration: summary(3, 200, 260), queue: summary(4, 3, 9) }]
});
const stats = {
    from: "2026-12-05", to: "2026-12-06", days: ["2026-12-05", "2026-12-06"],
    repositories: [
        { repository: "example/fast", workflows: [workflow("deploy.yml", 90)] },
        { repository: "example/slow", workflows: [workflow("workflow.yml", 725)] }
    ],
    collector: collector({ finishedAt: "2026-12-07T02:05:00Z", nextScheduledAt: "2026-12-08T02:00:00Z" })
};

test("durations format as seconds, minutes and hours", () => {
    const { context } = app();
    assert.equal(context.formatWorkflowDuration(null), "–");
    assert.equal(context.formatWorkflowDuration(42), "42s");
    assert.equal(context.formatWorkflowDuration(65), "1m 05s");
    assert.equal(context.formatWorkflowDuration(3720), "1h 02m");
});

test("stats load for the selected period and render the slowest repositories first with jobs and trend", async () => {
    const calls = [];
    const { context, get, timers } = app(async (url, options) => {
        calls.push([url, options]);
        return { ok: true, json: async () => stats };
    });
    get("workflowStatsDays").value = "30";

    await context.loadWorkflowStats();

    assert.deepEqual(JSON.parse(JSON.stringify(calls)), [["/internal/api/workflow-stats?days=30", { cache: "no-store" }]]);
    const cards = get("workflowStatsContainer").children;
    assert.deepEqual(cards.map(card => card.children[0].children[0].textContent), ["example/slow", "example/fast"]);
    assert.equal(cards[0].children[0].children[0].href, "https://github.com/example/slow/actions");
    const rendered = text(cards[0]);
    assert.match(rendered, /Deploy \(workflow\.yml\)/);
    assert.match(rendered, /75%/);
    assert.match(rendered, /12m 05s \/ 24m 10s/);
    assert.match(rendered, /5s \/ 40s/);
    assert.match(rendered, /workflow\.yml jobs \(1\)/);
    assert.match(rendered, /3m 20s \/ 4m 20s/);
    const trend = cards[0].children[1].children[1].children[0].children[5].children[0];
    assert.deepEqual(trend.children.map(bar => bar.className), ["workflow-stats-bar", "workflow-stats-bar failed"]);
    assert.equal(trend.children[1].style.height, "100%");
    assert.match(get("workflowStatsStatus").textContent, /^Last collected 2026-12-07 \d\d:05:00 \(5 runs\) · next run 2026-12-08 /);
    assert.deepEqual(timers, []);
});

test("collect now starts collection, disables the button and polls while running", async () => {
    const calls = [];
    const { context, get, timers } = app(async (url, options) => {
        calls.push([url, options?.method || "GET"]);
        if (url === "/internal/api/workflow-stats/collect") return { ok: true, status: 202 };
        return { ok: true, json: async () => ({ ...stats, repositories: [], collector: collector({ running: true, repositoriesDone: 1, runsCollected: 3 }) }) };
    });

    await context.collectWorkflowStats();

    assert.deepEqual(calls, [
        ["/internal/api/workflow-stats/collect", "POST"],
        ["/internal/api/workflow-stats?days=14", "GET"]
    ]);
    assert.equal(get("collectWorkflowStats").disabled, true);
    assert.equal(get("workflowStatsStatus").textContent, "Collecting workflow runs (1/2 repositories, 3 runs)...");
    assert.match(text(get("workflowStatsContainer")), /No deploy workflow runs collected between 2026-12-05 and 2026-12-06/);
    assert.deepEqual(timers, [5000]);
});

test("load failures are reported without clearing the period selection", async () => {
    const { context, get } = app(async () => ({ ok: false, status: 502 }));

    await context.loadWorkflowStats();

    assert.equal(get("workflowStatsError").textContent, "Could not load workflow stats: HTTP 502");
    assert.equal(get("workflowStatsStatus").textContent, "");
    assert.equal(get("workflowStatsDays").value, "14");
});
