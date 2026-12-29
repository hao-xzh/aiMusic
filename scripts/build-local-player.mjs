import { build } from "esbuild";
import { copyFile, mkdir, readFile, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const assets = join(root, "android-native/local-player/build/generated/playerAssets");
const out = join(root, "output");
const art = "pwa/artwork/originals";
await mkdir(join(assets, art), { recursive: true });
await mkdir(out, { recursive: true });
const bundle = await build({
  stdin: {
    contents: `import { createRoot } from "react-dom/client";
      import Player from "./page";
      createRoot(document.getElementById("app")).render(<Player/>);`,
    loader: "tsx",
    resolveDir: resolve(root, "src/app/pwa/probe"),
  },
  outfile: join(assets, "player.js"),
  bundle: true,
  write: false,
  minify: true,
  platform: "browser",
  target: "es2022",
  define: { "process.env.NODE_ENV": '"production"' },
  loader: { ".css": "local-css" },
  jsx: "automatic",
  legalComments: "inline",
});
let script = bundle.outputFiles.find(file => file.path.endsWith(".js")).text;
const css = bundle.outputFiles.find(file => file.path.endsWith(".css")).text;
const page = content => `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<title>Pipo · 本地音乐</title><style>*{box-sizing:border-box}html,body,#app{margin:0;height:100%;overflow:hidden}
#app{display:flex;flex-direction:column;height:100dvh}body{font-size:14px;line-height:1.5}button{font:inherit}</style>
${content.style}</head><body><div id="app"></div>${content.script}</body></html>`;
await Promise.all([
  writeFile(join(assets, "index.html"), page({
    style: '<link rel="stylesheet" href="player.css">',
    script: '<script src="player.js"></script>',
  })),
  writeFile(join(assets, "player.css"), css),
  writeFile(join(assets, "player.js"), script),
]);
for (const name of ["afterglow", "blue-hour", "first-light"]) {
  const path = art + "/" + name + ".png";
  const source = join(root, "public", path);
  await copyFile(source, join(assets, path));
  if (!script.includes("/" + path)) throw new Error("找不到封面引用 " + path);
  const bytes = await readFile(source);
  script = script.replaceAll("/" + path, "data:image/png;base64," + bytes.toString("base64"));
}
await writeFile(join(out, "Pipo-Local.html"), page({
  style: "<style>" + css + "</style>",
  script: "<script>" + script.replace(/<\/script/gi, "<\\/script") + "</script>",
}));
console.log("已生成 Android 离线资源与 output/Pipo-Local.html");
