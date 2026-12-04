const fs = require("node:fs");
const path = require("node:path");
const {version} = require("../package.json");

const [input, output, previous] = process.argv.slice(2);
const releaseUrl = "https://github.com/Ux1ew1/Mimohodom/releases/download/desktop-updates/";

function versionParts(value) {
  if (typeof value !== "string" || !/^\d+\.\d+\.\d+-\d+$/.test(value)) {
    throw new Error("Expected desktop version X.Y.Z-N");
  }
  return value.split(/[.-]/).map(Number);
}

function ensureNewVersion(old) {
  const oldParts = versionParts(old);
  const difference = versionParts(version).map((part, i) => part - oldParts[i]).find(n => n !== 0);
  if (!(difference > 0)) throw new Error(`Desktop version ${version} must be newer than ${old}`);
}

function filesIn(directory) {
  return fs.readdirSync(directory, {withFileTypes: true}).flatMap(entry => {
    const file = path.join(directory, entry.name);
    return entry.isDirectory() ? filesIn(file) : [file];
  });
}

function only(files, suffix) {
  const matches = files.filter(file => file.endsWith(suffix));
  if (matches.length !== 1) throw new Error(`Expected one ${suffix} artifact, found ${matches.length}`);
  return matches[0];
}

function signature(file) {
  const text = fs.readFileSync(file + ".sig", "utf8").trim();
  if (!text || !/^[A-Za-z0-9+/]+={0,2}$/.test(text)) throw new Error(`Invalid signature file for ${file}`);
  return text;
}

versionParts(version);
if (previous && fs.existsSync(previous)) {
  ensureNewVersion(JSON.parse(fs.readFileSync(previous, "utf8")).version);
}
const files = filesIn(input);
const windows = only(files, "_x64-setup.exe");
const mac = only(files, ".app.tar.gz");
const dmg = only(files, ".dmg");
const windowsName = `Mimohodom_${version}_x64-setup.exe`;
if (path.basename(windows) !== windowsName) throw new Error(`Expected Windows installer ${windowsName}`);
const macName = `Mimohodom_${version}_universal.app.tar.gz`;
const macEntry = {url: releaseUrl + macName, signature: signature(mac)};
const manifest = {
  version,
  pub_date: new Date().toISOString(),
  platforms: {
    "windows-x86_64": {url: releaseUrl + windowsName, signature: signature(windows)},
    "darwin-x86_64": macEntry,
    "darwin-aarch64": macEntry,
  },
};

fs.mkdirSync(output, {recursive: true});
fs.copyFileSync(windows, path.join(output, windowsName));
fs.copyFileSync(mac, path.join(output, macName));
fs.copyFileSync(dmg, path.join(output, `Mimohodom_${version}_universal.dmg`));
fs.writeFileSync(path.join(output, "latest.json"), JSON.stringify(manifest, null, 2) + "\n");
