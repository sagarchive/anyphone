// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
// site/site.js: the notch acts out the part of the day that is being read.
const notch = document.getElementById("notch"), left = document.getElementById("left"), right = document.getElementById("right"), more = document.getElementById("more");
let clock = 0, scene = "";

/** One of three shapes: idle, small (beside the notch) or open. Buttons are [label, look, what happens]. */
function show(state, a = "", b = "", title = "", detail = "", buttons = [], bar = null) {
  clearInterval(clock);
  notch.dataset.state = state;
  [left.textContent, right.textContent] = [a, b];
  if (state !== "open") return;
  const words = document.createElement("div"), name = document.createElement("b"), line = document.createElement(bar === null ? "small" : "span");
  name.textContent = title;
  if (bar === null) line.textContent = detail;
  else {
    line.className = "bar";
    line.style.display = "block";
    line.innerHTML = `<i style="width:${bar}%"></i>`;
  }
  words.append(name, line);
  more.replaceChildren(words, ...buttons.map(([label, look, act]) => {
    const x = document.createElement("button");
    x.type = "button";
    x.textContent = label;
    x.className = look;
    x.onclick = act;
    return x;
  }));
}

function talk(where = "Mac") {
  const began = Date.now(), other = where === "Mac" ? "Phone" : "Mac";
  const time = () => { const s = Math.floor((Date.now() - began) / 1000); return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`; };
  show("open", "0:00", "", "Asha Patel", where === "Mac" ? "Talking on this Mac" : "Talking on the phone", [[`Use ${other}`, "", () => talk(other)], ["End", "no", () => show("small", "Call ended", "")]]);
  clock = setInterval(() => { left.textContent = time(); }, 500);
}

const scenes = {
  call: () => show("open", "Incoming", "", "Asha Patel", "Incoming call", [["Decline", "no", () => show("small", "Declined", "")], ["Answer", "yes", () => talk()]]),
  code: () => show("open", "Bank", "now", "482 913 is your code", "Do not share it", [["Copy 482913", "yes", (e) => {
    navigator.clipboard?.writeText("482913").catch(() => {});
    e.target.textContent = "Copied";
  }]]),
  copy: () => show("small", "Clipboard", "in step"),
  file: () => show("open", "Receiving", "40 MB", "IMG_2041.jpg", "", [], 100),
  ride: () => show("small", "Your ride", "4 min"),
  away: () => show("idle"),
};

function play(name) {
  if (name === scene) return;
  scene = name;
  scenes[name]();
}

// Whatever is nearest to the middle of the window is being read. The notch waits until the page has come to rest
// there, so a link in the menu does not play every part it passes; where there is nothing to act out it closes.
const parts = [...document.querySelectorAll("[data-scene]")];
let reading = null, rest = 0;
const seen = new IntersectionObserver((all) => {
  for (const e of all) {
    if (e.isIntersecting) reading = e.target;
    else if (reading === e.target) reading = null;
  }
  if (reading) parts.forEach((p) => p.classList.toggle("now", p === reading));
  clearTimeout(rest);
  rest = setTimeout(() => play(reading ? reading.dataset.scene : "away"), 250);
}, { rootMargin: "-45% 0px -45% 0px" });
parts.forEach((p) => seen.observe(p));

document.getElementById("ring").onclick = () => scenes.call();
document.getElementById("copy").onclick = (e) => {
  const text = document.getElementById("mac").value.trim();
  document.getElementById("phone").textContent = text || "Nothing copied yet";
  e.currentTarget.textContent = "Copied";
  show("small", "Clipboard", "copied");
  setTimeout(() => { document.getElementById("copy").textContent = "Copy"; }, 1500);
};
