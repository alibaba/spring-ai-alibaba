// Compatibility entry point for the local, in-process demo.
import { main } from "../../app-server/dist/main.js";
await main({ demo: true });
