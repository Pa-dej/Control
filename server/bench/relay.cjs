const { spawn, execFileSync } = require("node:child_process");
const { randomUUID, randomBytes } = require("node:crypto");
const { mkdtempSync, readFileSync, rmSync, rmdirSync, writeFileSync } = require("node:fs");
const { tmpdir } = require("node:os");
const { join, resolve } = require("node:path");
const { performance } = require("node:perf_hooks");
const { setTimeout: delay } = require("node:timers/promises");

const [, , executable, pairsArg = "16", secondsArg = "15", profile = "both"] = process.argv;
const pairs = Number(pairsArg);
const seconds = Number(secondsArg);
const largeIntervalMs = Number(process.env.CONTROL_BENCH_LARGE_INTERVAL_MS ?? 250);
const smallIntervalMs = Number(process.env.CONTROL_BENCH_SMALL_INTERVAL_MS ?? 0);
if (!executable || !Number.isSafeInteger(pairs) || pairs < 1 || seconds < 1 ||
    !Number.isFinite(seconds) || !Number.isFinite(largeIntervalMs) || largeIntervalMs < 1 ||
    !Number.isFinite(smallIntervalMs) || smallIntervalMs < 0 ||
    !["both", "small", "large"].includes(profile)) {
    throw Error("Usage: node bench/relay.cjs <backend> [pairs=16] [seconds=15] [both|small|large]");
}

function sampleCpu(pid) {
    if (process.platform === "win32") {
        const ticks = execFileSync("powershell.exe", ["-NoProfile", "-NonInteractive", "-Command",
            `(Get-Process -Id ${pid}).TotalProcessorTime.Ticks`], { encoding: "utf8", windowsHide: true });
        return Number(ticks.trim()) / 10;
    }
    const stat = readFileSync(`/proc/${pid}/stat`, "utf8");
    const fields = stat.slice(stat.lastIndexOf(")") + 2).split(" ");
    const clock = Number(execFileSync("getconf", ["CLK_TCK"], { encoding: "utf8" }));
    return (Number(fields[11]) + Number(fields[12])) * 1_000_000 / clock;
}

class Client {
    constructor(url, player) {
        this.socket = new WebSocket(url);
        this.socket.binaryType = "arraybuffer";
        this.events = [];
        this.onPacket = () => { throw Error("Unexpected binary packet"); };
        this.socket.onmessage = ({ data }) => {
            try {
                if (typeof data === "string") this.events.push(JSON.parse(data));
                else this.onPacket(Buffer.from(data));
            } catch (error) {
                this.failure = error;
            }
        };
        this.open = new Promise((resolve, reject) => {
            this.socket.onopen = () => {
                this.send("hello", { version: 2, player: player.id, token: player.token });
                this.heartbeat = setInterval(() => this.send("ping"), 2_000);
                resolve();
            };
            this.socket.onerror = () => reject(Error("WebSocket connection failed"));
        });
    }

    send(type, fields) {
        if (this.socket.readyState === WebSocket.OPEN) this.socket.send(JSON.stringify({ type, ...fields }));
    }

    async event(type, predicate = () => true) {
        const deadline = performance.now() + 10_000;
        while (performance.now() < deadline) {
            if (this.failure) throw this.failure;
            const error = this.events.find(event => event.type === "error");
            if (error) throw Error(error.message);
            const index = this.events.findIndex(event => event.type === type && predicate(event));
            if (index !== -1) return this.events.splice(index, 1)[0];
            await delay(5);
        }
        throw Error(`Missing ${type}`);
    }

    close() {
        clearInterval(this.heartbeat);
        this.socket.close();
    }
}

async function session(controller, target, player) {
    target.send("presence", { available: true });
    await controller.event("presence", event => event.player === player);
    controller.send("invite", { target: player });
    const { id } = await target.event("request");
    await controller.event("requested");
    target.send("answer", { id, accept: true });
    await Promise.all([target.event("starting"), controller.event("starting")]);
    target.send("snapshot_profile", { id, profile: player, name: "Bench", channels: [] });
    target.send("snapshot_end", { id });
    await controller.event("snapshot_end");
    controller.send("ready", { id });
    await Promise.all([target.event("started"), controller.event("started")]);
    return Buffer.from(id.replaceAll("-", ""), "hex");
}

async function measure(directions, large, pid, duration) {
    const sizes = large ? [102_400, 524_288, 2_097_152] : [100, 200, 320, 500];
    const frames = sizes.map(size => Buffer.alloc(size, 0xa5));
    const latencies = new Uint32Array(1_000_001);
    let packets = 0;
    let bytes = 0;
    const expected = directions.map(() => 0);
    for (const [index, { receiver }] of directions.entries()) {
        receiver.onPacket = data => {
            const time = data.readBigInt64BE(25);
            const sequence = Number(data.readBigUInt64BE(16));
            const direction = directions[index];
            if (sequence !== direction.received + 1 || data.at(-1) !== 0xa5 ||
                !data.subarray(0, 16).equals(direction.id)) throw Error("Relay corrupted packet order or payload");
            direction.received = sequence;
            expected[index]--;
            packets++;
            bytes += data.length;
            const bucket = Math.min(latencies.length - 1, Math.ceil(Number(process.hrtime.bigint() - time) / 10_000));
            latencies[bucket]++;
        };
    }
    const cpuBefore = sampleCpu(pid);
    const loadBefore = process.cpuUsage();
    const start = performance.now();
    const end = start + duration * 1_000;
    const interval = large ? largeIntervalMs : smallIntervalMs;
    const next = directions.map((_, index) => start + (index * interval / directions.length));
    while (performance.now() < end) {
        const now = performance.now();
        for (const [index, direction] of directions.entries()) {
            const { sender, id } = direction;
            if (sender.failure) throw sender.failure;
            if (sender.socket.readyState !== WebSocket.OPEN || sender.events.some(event => event.type === "ended" ||
                event.type === "error")) throw Error(`Relay ended direction ${index}`);
            const window = interval > 0 ? Number(now >= next[index]) : 16;
            const capacity = window - expected[index];
            for (let sent = 0; sent < capacity; sent++) {
                const frame = frames[direction.sent % frames.length];
                id.copy(frame);
                frame.writeBigUInt64BE(BigInt(++direction.sent), 16);
                frame[24] = 0;
                frame.writeBigInt64BE(process.hrtime.bigint(), 25);
                sender.socket.send(frame);
                expected[index]++;
                if (interval > 0) next[index] = now + interval;
            }
        }
        await delay(1);
    }
    for (let attempt = 0; expected.some(count => count !== 0); attempt++) {
        const failed = directions.find(direction => direction.receiver.failure);
        if (failed) throw failed.receiver.failure;
        if (attempt === 2000) throw Error("Relay did not drain all packets");
        await delay(1);
    }
    const elapsed = (performance.now() - start) / 1000;
    const load = process.cpuUsage(loadBefore);
    const cpu = sampleCpu(pid) - cpuBefore;
    let percentile = Math.ceil(packets * 0.99);
    const p99 = latencies.findIndex(count => (percentile -= count) <= 0) / 100;
    return {
        packets,
        packetsPerSec: Math.round(packets / elapsed),
        mibPerSec: +(bytes / elapsed / 2 ** 20).toFixed(1),
        p99Ms: p99,
        relayCpuUsPerPacket: +(cpu / packets).toFixed(3),
        generatorCpuUsPerPacket: +((load.user + load.system) / packets).toFixed(3),
    };
}

async function run() {
    const work = mkdtempSync(join(tmpdir(), "control-bench-"));
    const players = Array.from({ length: pairs * 2 }, (_, index) => ({
        id: randomUUID(), name: `B${index}`, token: randomBytes(24).toString("hex"),
    }));
    const accounts = join(work, "accounts.json");
    writeFileSync(accounts, JSON.stringify(Object.fromEntries(players.map(({ id, name, token }) => [id, { name, token }]))));
    const backend = spawn(resolve(executable), [], {
        env: { ...process.env, CONTROL_ACCOUNTS: accounts, CONTROL_BIND: "127.0.0.1:0" },
        stdio: ["ignore", "ignore", "pipe"], windowsHide: true,
    });
    let stderr = "";
    let spawnError;
    backend.on("error", error => { spawnError = error; });
    backend.stderr.on("data", data => { stderr += data; });
    const clients = [];
    try {
        let port;
        for (let attempt = 0; attempt < 100 && !port; attempt++) {
            if (spawnError) throw spawnError;
            if (backend.exitCode !== null) throw Error(stderr);
            port = stderr.match(/listening on 127\.0\.0\.1:(\d+)/)?.[1];
            if (!port) await delay(50);
        }
        if (!port) throw Error(`Relay did not start\n${stderr}`);
        console.log(JSON.stringify({ pid: backend.pid, pairs, seconds, smallIntervalMs, largeIntervalMs }));
        for (const player of players) clients.push(new Client(`ws://127.0.0.1:${port}/control`, player));
        await Promise.all(clients.map(async client => { await client.open; await client.event("hello"); }));
        const sessions = await Promise.all(Array.from({ length: pairs }, (_, i) =>
            session(clients[i * 2], clients[i * 2 + 1], players[i * 2 + 1].id)));
        const directions = sessions.flatMap((id, i) => [
            { id, sender: clients[i * 2], receiver: clients[i * 2 + 1], sent: 0, received: 0 },
            { id, sender: clients[i * 2 + 1], receiver: clients[i * 2], sent: 0, received: 0 },
        ]);
        for (const test of (profile === "both" ? ["small", "large"] : [profile])) {
            await measure(directions, test === "large", backend.pid, 1);
            console.log(JSON.stringify({ profile: test, ...await measure(directions, test === "large", backend.pid, seconds) }));
        }
    } finally {
        clients.forEach(client => client.close());
        if (backend.pid && backend.exitCode === null) backend.kill();
        rmSync(accounts, { force: true });
        rmdirSync(work);
    }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
