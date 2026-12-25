import { main } from "../../scripts/app-check.ts";

// What scripts/check-app.ts does, but with the server of the test and less patience.
await main(process.env.TEST_API!, 700);
