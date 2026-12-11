const { mkdirSync, writeFileSync } = require("node:fs");
const { spawnSync } = require("node:child_process");
const path = require("node:path");

const desktop = path.resolve(__dirname, "..");
const out = path.join(desktop, "target", "gguf-package");
const source = path.join(desktop, "local-runner");
const args = process.argv.slice(2);
const targetIndex = args.indexOf("--target");
const target = targetIndex >= 0 ? args[targetIndex + 1]
  : args.find(arg => arg.startsWith("--target="))?.split("=")[1];
const win = process.platform === "win32";
const cmake = process.env.MIMO_CMAKE || "cmake";
const binary = win ? "mimo-gguf.exe" : "mimo-gguf";

function run(program, command, env = process.env) {
  const result = spawnSync(program, command, { cwd: desktop, stdio: "inherit", env, windowsHide: true });
  if (result.error) throw result.error;
  if (result.status !== 0) process.exit(result.status || 1);
}

function build(arch) {
  const buildDir = path.join(out, arch + "-build");
  const install = path.join(out, arch);
  const platform = win ? ["-A", "x64"]
    : process.platform === "darwin" ? ["-DCMAKE_OSX_ARCHITECTURES=" + arch, "-DCMAKE_SYSTEM_PROCESSOR=" + arch] : [];
  run(cmake, ["-S", source, "-B", buildDir, "-DCMAKE_BUILD_TYPE=Release", ...platform]);
  run(cmake, ["--build", buildDir, "--config", "Release", "--target", "mimo-gguf", "--parallel", "4"]);
  run(cmake, ["--install", buildDir, "--config", "Release", "--prefix", install]);
  return path.join(install, binary);
}

mkdirSync(out, { recursive: true });
let executable;
if (target === "universal-apple-darwin") {
  const intel = build("x86_64"), arm = build("arm64");
  executable = path.join(out, binary);
  run("lipo", ["-create", intel, arm, "-output", executable]);
} else {
  executable = build(win ? "x64" : (target?.startsWith("x86_64") || process.arch === "x64" ? "x86_64" : "arm64"));
}
const license = path.resolve(desktop,"../native/llama.cpp/LICENSE");
const config = path.join(out,"bundle.json");
writeFileSync(config, JSON.stringify({ bundle: { resources: { [executable]: binary, [license]: "llama.cpp-LICENSE.txt" } } }));
const cli = path.join(desktop,"node_modules/@tauri-apps/cli/tauri.js");
run(process.execPath, [cli, "build", ...args, "--config", config]);
