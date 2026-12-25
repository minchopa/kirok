import { cloudflareTest } from "@cloudflare/vitest-plugin";
import { defineConfig } from "vitest/config";
import { testKey } from "./test/keys.ts";

// Neither statistics nor the place of this machine is asked of Cloudflare.
process.env.WRANGLER_SEND_METRICS = "false";
process.env.CLOUDFLARE_CF_FETCH_ENABLED = "false";
// Something of wrangler dev alone: it reads to the end what a Worker left unread.
process.env.WRANGLER_DISABLE_REQUEST_BODY_DRAINING = "true";

const { privateKey, publicKey } = testKey();

export default defineConfig({
  test: {
    maxWorkers: 2,
    projects: [
      {
        plugins: [
          cloudflareTest({
            wrangler: { configPath: "./wrangler.toml" },
            remoteBindings: false,
            miniflare: {
              // The settings of wrangler.toml, but for what workerd cannot do locally and what must not come from .dev.vars.
              bindings: {
                ACCEPTING: "1", DO_JURISDICTION: "", GITHUB_API: "https://github.invalid", GH_APP_ID: "4242", GH_INSTALLATION_ID: "77",
                GH_PRIVATE_KEY: privateKey, TEST_PUBLIC_KEY: publicKey,
              },
              // Nothing leaves this machine, whatever a test forgets.
              outboundService: () => new Response("no network in tests", { status: 599 }) as never,
            },
          }),
        ],
        test: { name: "worker", include: ["test/worker/**/*.test.ts"] },
      },
      { test: { name: "node", include: ["test/node/**/*.test.ts"], testTimeout: 30_000 } },
    ],
  },
});
