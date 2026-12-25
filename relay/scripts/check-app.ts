import { main } from "./app-check.ts";

// The address stands here and nowhere else: no option and no variable can send the key to another server.
await main("https://api.github.com");
