const pwaStandalone = process.env.PIPO_PWA_STANDALONE === "1";

/** @type {import('next').NextConfig} */
const nextConfig = {
  output: pwaStandalone ? "standalone" : undefined,
  distDir: pwaStandalone ? ".next-router" : ".next",
  // Runtime sessions and host binaries are never deployment inputs.
  outputFileTracingExcludes: {
    "/*": ["./.pwa-data/**/*", "./services/pwa-bridge/target/**/*"],
  },
  pageExtensions: ["pwa.ts", "tsx", "ts", "jsx", "js"],
  images: { unoptimized: true },
};

module.exports = nextConfig;
