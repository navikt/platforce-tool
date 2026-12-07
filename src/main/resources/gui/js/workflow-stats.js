let workflowStatsData = null;
let workflowStatsLoading = false;
let workflowStatsPoll = null;

function formatWorkflowDuration(seconds) {
    if (seconds === null || seconds === undefined) return "–";
    if (seconds < 60) return `${seconds}s`;
    const hours = Math.floor(seconds / 3600);
    const minutes = Math.floor((seconds % 3600) / 60);
    const rest = String(seconds % 60).padStart(2, "0");
    return hours ? `${hours}h ${String(minutes).padStart(2, "0")}m` : `${minutes}m ${rest}s`;
}

function formatWorkflowSummary(summary) {
    return `${formatWorkflowDuration(summary.medianSeconds)} / ${formatWorkflowDuration(summary.p90Seconds)}`;
}

function workflowStatsCollectorText(collector) {
    if (collector.running) {
        return `Collecting workflow runs (${collector.repositoriesDone}/${collector.repositoriesTotal} repositories, ${collector.runsCollected} runs)...`;
    }
    const parts = [];
    if (collector.finishedAt) parts.push(`Last collected ${formatDeploymentTimestamp(collector.finishedAt)} (${collector.runsCollected} runs)`);
    if (collector.failures.length) parts.push(`${collector.failures.length} repository day(s) failed`);
    if (collector.error) parts.push(`Collection failed: ${collector.error}`);
    if (collector.nextScheduledAt) parts.push(`next run ${formatDeploymentTimestamp(collector.nextScheduledAt)}`);
    return parts.join(" · ");
}

function workflowStatsCell(row, text, header = false) {
    const cell = document.createElement(header ? "th" : "td");
    cell.textContent = text;
    row.appendChild(cell);
    return cell;
}

function workflowStatsTable(label, headings, rows) {
    const table = document.createElement("table");
    table.className = "workflow-stats-table";
    table.setAttribute("aria-label", label);
    const head = document.createElement("thead");
    const headRow = document.createElement("tr");
    headings.forEach(heading => workflowStatsCell(headRow, heading, true));
    head.appendChild(headRow);
    const body = document.createElement("tbody");
    rows.forEach(row => body.appendChild(row));
    table.append(head, body);
    return table;
}

function workflowStatsTrend(daily) {
    const trend = document.createElement("span");
    trend.className = "workflow-stats-trend";
    const max = Math.max(1, ...daily.map(day => day.medianSeconds || 0));
    daily.forEach(day => {
        const bar = document.createElement("span");
        bar.className = day.failures ? "workflow-stats-bar failed" : "workflow-stats-bar";
        bar.style.height = `${day.medianSeconds ? Math.max(10, Math.round(day.medianSeconds / max * 100)) : 0}%`;
        bar.title = `${day.day}: ${day.runs} run(s), ${day.failures} failed, median ${formatWorkflowDuration(day.medianSeconds)}`;
        trend.appendChild(bar);
    });
    return trend;
}

function workflowStatsJobs(repository, workflow) {
    const details = document.createElement("details");
    details.className = "workflow-stats-jobs";
    const summary = document.createElement("summary");
    summary.textContent = `${workflow.workflowFile} jobs (${workflow.jobs.length})`;
    details.appendChild(summary);
    details.appendChild(workflowStatsTable(`${repository} ${workflow.workflowFile} jobs`,
        ["Job", "Runs", "Duration median / p90", "Queue median / p90"],
        workflow.jobs.map(job => {
            const row = document.createElement("tr");
            workflowStatsCell(row, job.name, true).scope = "row";
            workflowStatsCell(row, String(job.runs));
            workflowStatsCell(row, formatWorkflowSummary(job.duration));
            workflowStatsCell(row, formatWorkflowSummary(job.queue));
            return row;
        })));
    return details;
}

function slowestWorkflowMedian(repository) {
    return Math.max(...repository.workflows.map(workflow => workflow.duration.medianSeconds || 0));
}

function renderWorkflowStats() {
    const container = document.getElementById("workflowStatsContainer");
    container.replaceChildren();
    if (!workflowStatsData) return;
    if (!workflowStatsData.repositories.length) {
        const empty = document.createElement("p");
        empty.textContent = `No deploy workflow runs collected between ${workflowStatsData.from} and ${workflowStatsData.to}.`;
        container.appendChild(empty);
        return;
    }
    [...workflowStatsData.repositories]
        .sort((a, b) => slowestWorkflowMedian(b) - slowestWorkflowMedian(a) || a.repository.localeCompare(b.repository))
        .forEach(repository => {
            const card = document.createElement("section");
            card.className = "repo workflow-stats-repository";
            const heading = document.createElement("h2");
            const link = document.createElement("a");
            link.className = "repo-name-link";
            link.textContent = repository.repository;
            link.href = `https://github.com/${repository.repository.split("/").map(encodeURIComponent).join("/")}/actions`;
            link.target = "_blank";
            link.rel = "noopener noreferrer";
            heading.appendChild(link);
            card.appendChild(heading);
            card.appendChild(workflowStatsTable(`${repository.repository} workflows`,
                ["Workflow", "Runs", "Success", "Duration median / p90", "Job queue median / p90", "Daily median"],
                repository.workflows.map(workflow => {
                    const row = document.createElement("tr");
                    const name = workflowStatsCell(row, `${workflow.workflowName} (${workflow.workflowFile})`, true);
                    name.scope = "row";
                    workflowStatsCell(row, String(workflow.runs));
                    const success = workflowStatsCell(row, `${Math.round(workflow.successes / workflow.runs * 100)}%`);
                    success.title = `${workflow.successes} succeeded, ${workflow.failures} failed`;
                    workflowStatsCell(row, formatWorkflowSummary(workflow.duration));
                    workflowStatsCell(row, formatWorkflowSummary(workflow.queue));
                    workflowStatsCell(row, "").appendChild(workflowStatsTrend(workflow.daily));
                    return row;
                })));
            repository.workflows
                .filter(workflow => workflow.jobs.length)
                .forEach(workflow => card.appendChild(workflowStatsJobs(repository.repository, workflow)));
            container.appendChild(card);
        });
}

function scheduleWorkflowStatsPoll() {
    clearTimeout(workflowStatsPoll);
    workflowStatsPoll = null;
    if (workflowStatsData?.collector.running && document.getElementById("workflowStatsTab").style.display === "block") {
        workflowStatsPoll = setTimeout(loadWorkflowStats, 5000);
    }
}

async function loadWorkflowStats() {
    if (workflowStatsLoading) return;
    workflowStatsLoading = true;
    const status = document.getElementById("workflowStatsStatus");
    const error = document.getElementById("workflowStatsError");
    error.textContent = "";
    if (!workflowStatsData) status.textContent = "Loading workflow stats...";
    try {
        const days = document.getElementById("workflowStatsDays").value;
        const response = await fetch(`/internal/api/workflow-stats?days=${encodeURIComponent(days)}`, { cache: "no-store" });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        workflowStatsData = await response.json();
        status.textContent = workflowStatsCollectorText(workflowStatsData.collector);
        document.getElementById("collectWorkflowStats").disabled = workflowStatsData.collector.running;
        renderWorkflowStats();
    } catch (failure) {
        console.error("Could not load workflow stats", failure);
        status.textContent = "";
        error.textContent = `Could not load workflow stats: ${failure.message}`;
    } finally {
        workflowStatsLoading = false;
        scheduleWorkflowStatsPoll();
    }
}

async function collectWorkflowStats() {
    const button = document.getElementById("collectWorkflowStats");
    const error = document.getElementById("workflowStatsError");
    button.disabled = true;
    error.textContent = "";
    try {
        const response = await fetch("/internal/api/workflow-stats/collect", { method: "POST", cache: "no-store" });
        if (!response.ok && response.status !== 409) throw new Error(`HTTP ${response.status}`);
    } catch (failure) {
        console.error("Could not start workflow stats collection", failure);
        error.textContent = `Could not start collection: ${failure.message}`;
        button.disabled = false;
        return;
    }
    await loadWorkflowStats();
}
