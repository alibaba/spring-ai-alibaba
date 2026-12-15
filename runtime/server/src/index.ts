#!/usr/bin/env node
import { startRuntime } from "./host.js";
const { server, stop } = await startRuntime();
console.log("Durable Runtime", server.address());
process.on("SIGINT", stop);
process.on("SIGTERM", stop);
