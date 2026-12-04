"use strict";

// Offsets and markers follow Android TextFormat, including escaped and combined markers.
const NoteFormat = (() => {
  const styles = [1, 2, 4], escapable = /[*~\\]/;

  function parse(raw) {
    const changes = new Uint8Array(raw.length + 1);
    const hidden = new Uint8Array(raw.length);
    const markers = [], open = [];
    for (let at = 0; at < raw.length;) {
      const ch = raw[at];
      if (ch === "\\" && escapable.test(raw[at + 1] || "")) {
        hidden[at] = 1; at += 2; continue;
      }
      if (ch !== "*" && ch !== "~") { at++; continue; }
      let end = at + 1;
      while (raw[end] === ch) end++;
      const length = end - at;
      const bits = ch === "*" && length <= 3 ? length : ch === "~" && length === 2 ? 4 : 0;
      if (bits) {
        const marker = { at, end, matched: 0 };
        markers.push(marker);
        for (const bit of styles) {
          if (!(bits & bit)) continue;
          const first = open[bit];
          if (!first) {
            if (end < raw.length && !/\s/.test(raw[end])) open[bit] = marker;
          } else if (at && !/\s/.test(raw[at - 1])) {
            if (first.end < at) {
              changes[first.end] ^= bit; changes[at] ^= bit;
              first.matched |= bit; marker.matched |= bit;
            }
            open[bit] = null;
          }
        }
      }
      at = end;
    }
    for (const { at, matched } of markers) hidden.fill(1, at, at + (matched === 4 ? 2 : matched));
    const positions = [], flags = [];
    let text = "", active = 0;
    for (let at = 0; at < raw.length; at++) {
      active ^= changes[at];
      positions.push(text.length);
      if (!hidden[at]) { text += raw[at]; flags.push(active); }
    }
    positions.push(text.length);
    return { text, flags, positions };
  }

  function encode(text, flags) {
    for (const { 0: space, index } of text.matchAll(/\s+/g)) {
      flags.fill((flags[index - 1] || 0) & (flags[index + space.length] || 0), index, index + space.length);
    }
    let raw = "", previous = 0;
    const before = [], after = [];
    for (let at = 0; at <= text.length; at++) {
      const style = flags[at] || 0, change = style ^ previous, ch = text[at];
      before.push(raw.length);
      if (change & previous & 4) raw += "~~";
      raw += "*".repeat(change & 3);
      if (change & style & 4) raw += "~~";
      after.push(raw.length);
      if (ch === "*" || ch === "~" || ch === "\\" &&
          (escapable.test(text[at + 1] || "") || style !== (flags[at + 1] || 0))) raw += "\\";
      raw += ch || "";
      previous = style;
    }
    return { raw, before, after };
  }

  function prefix(line) {
    const indent = line.match(/^[ \t]*/)[0];
    const rest = line.slice(indent.length);
    const marker = rest.match(/^(?:- \[[ xX]\](?: |$)|[-•] |\d+[.)] )/)?.[0] || "";
    const kind = marker.startsWith("- [") ? "check" : /^\d/.test(marker) ? "number" : marker ? "bullet" : "";
    return { indent, marker, kind, body: rest.slice(marker.length) };
  }

  function change(text, start, end, style) {
    const cursor = start === end;
    const first = start ? text.lastIndexOf("\n", start - 1) + 1 : 0;
    let last = text.indexOf("\n", cursor ? end : end - 1);
    if (last < 0) last = text.length;
    let offset = first;
    const lines = text.slice(first, last).split("\n").map(line => {
      const p = prefix(line), at = offset;
      offset += line.length + 1;
      const bodyStart = p.indent.length + p.marker.length;
      const parsed = parse(p.body);
      const position = i => parsed.positions[Math.max(0, Math.min(i - at - bodyStart, p.body.length))];
      let left = cursor ? 0 : position(start), right = cursor ? parsed.text.length : position(end);
      while (left < right && /\s/.test(parsed.text[left])) left++;
      while (right > left && /\s/.test(parsed.text[right - 1])) right--;
      return { line, p, at, parsed, left, right, position, bodyStart };
    });
    const inline = typeof style === "number";
    const targets = lines.filter(l => inline ? l.left < l.right : l.line.trim());
    if (!targets.length) return { text, start, end };
    const remove = targets.every(l => inline
      ? l.parsed.flags.slice(l.left, l.right).every((flag, i) => /\s/.test(l.parsed.text[l.left + i]) || (flag & style))
      : l.p.kind === style);
    let next = first, number = 0, from = start, to = end;
    const replacement = lines.map(l => {
      let raw = l.line, map = i => i - l.at;
      if (inline && l.left < l.right) {
        const { text, flags } = l.parsed;
        for (let i = l.left; i < l.right; i++) flags[i] = remove ? flags[i] & ~style : flags[i] | style;
        const encoded = encode(text, flags);
        raw = l.line.slice(0, l.bodyStart) + encoded.raw;
        map = (i, right) => {
          const p = l.position(i);
          if (i - l.at < l.bodyStart) return i - l.at;
          return l.bodyStart + ((right || cursor && p === text.length) ? encoded.before : encoded.after)[p];
        };
      } else if (!inline && l.line.trim()) {
        number++;
        const marker = remove ? "" : style === "number" ? number + ". "
          : l.p.kind === style ? l.p.marker : style === "check" ? "- [ ] " : "- ";
        raw = l.p.indent + marker + l.p.body;
        map = i => {
          const pos = i - l.at;
          if (marker === l.p.marker || pos < l.p.indent.length || pos === l.p.indent.length && l.p.marker) return pos;
          return l.p.indent.length + marker.length + Math.max(0, pos - l.bodyStart);
        };
      }
      if (start >= l.at && start <= l.at + l.line.length) from = next + map(start, false);
      if (end >= l.at && end <= l.at + l.line.length) to = next + map(end, !cursor);
      next += raw.length + 1;
      return raw;
    }).join("\n");
    if (end > last) to = end + replacement.length - (last - first);
    return { text: text.slice(0, first) + replacement + text.slice(last), start: from, end: Math.max(from, to) };
  }

  return { parse, prefix, change };
})();
