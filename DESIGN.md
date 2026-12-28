---
version: alpha
name: AnyPhone
description: A tool for using an Android phone from a Mac. Monochrome, one typeface, one grid.
colors:
  primary: "#12110F"
  on-primary: "#F3F0E9"
  signal: "#C8181E"
  on-signal: "#FFFFFF"
  light:
    surface: "#F3F0E9"
    module: "#FCFAF6"
    inset: "#E6E2D8"
    ink: "#12110F"
    on-ink: "#F3F0E9"
    soft: "#5C5850"
    line: "#D5D0C4"
    edge: "#7E796E"
    signal-text: "#B8141A"
  dark:
    surface: "#000000"
    module: "#151514"
    inset: "#262523"
    ink: "#F5F3EE"
    on-ink: "#000000"
    soft: "#A8A49B"
    line: "#2B2A28"
    edge: "#7C786F"
    signal-text: "#FF6B63"
typography:
  mac:
    title:
      fontFamily: Space Grotesk
      fontSize: 20px
      fontWeight: 700
      lineHeight: 24px
    heading:
      fontFamily: Space Grotesk
      fontSize: 17px
      fontWeight: 700
      lineHeight: 22px
    name:
      fontFamily: Space Grotesk
      fontSize: 13px
      fontWeight: 700
      lineHeight: 16px
    body:
      fontFamily: Space Grotesk
      fontSize: 13px
      fontWeight: 400
      lineHeight: 16px
    detail:
      fontFamily: Space Grotesk
      fontSize: 12px
      fontWeight: 400
      lineHeight: 16px
    amount:
      fontFamily: Space Mono
      fontSize: 12px
      fontWeight: 400
      lineHeight: 16px
    readout:
      fontFamily: Space Grotesk
      fontSize: 56px
      fontWeight: 700
      lineHeight: 64px
  phone:
    title:
      fontFamily: Space Grotesk
      fontSize: 28px
      fontWeight: 700
      lineHeight: 36px
    heading:
      fontFamily: Space Grotesk
      fontSize: 20px
      fontWeight: 700
      lineHeight: 28px
    name:
      fontFamily: Space Grotesk
      fontSize: 16px
      fontWeight: 700
      lineHeight: 24px
    body:
      fontFamily: Space Grotesk
      fontSize: 16px
      fontWeight: 400
      lineHeight: 24px
    detail:
      fontFamily: Space Grotesk
      fontSize: 14px
      fontWeight: 400
      lineHeight: 20px
    amount:
      fontFamily: Space Mono
      fontSize: 13px
      fontWeight: 400
      lineHeight: 16px
    readout:
      fontFamily: Space Grotesk
      fontSize: 56px
      fontWeight: 700
      lineHeight: 64px
rounded:
  inner: 8px
  module: 16px
  button-mac: 8px
  button-phone: 12px
  full: 999px
spacing:
  half: 4px
  gap: 8px
  inside: 12px
  edge: 16px
  page: 24px
  cell-min: 72px
  tile: 80px
  target-mac: 32px
  target-phone: 48px
motion:
  press:
    duration: 100ms
    delay: 0ms
    timingFunction: ease-out
  surface-enter:
    duration: 200ms
    delay: 0ms
    timingFunction: cubic-bezier(0.23, 1, 0.32, 1)
  surface-exit:
    duration: 120ms
    delay: 0ms
    timingFunction: ease-out
components:
  module:
    backgroundColor: "{colors.light.module}"
    textColor: "{colors.light.ink}"
    typography: "{typography.mac.detail}"
    rounded: "{rounded.module}"
    padding: "{spacing.inside}"
    height: "{spacing.tile}"
  module-dark:
    backgroundColor: "{colors.dark.module}"
    textColor: "{colors.dark.ink}"
  module-on:
    backgroundColor: "{colors.light.ink}"
    textColor: "{colors.light.on-ink}"
  module-live:
    backgroundColor: "{colors.signal}"
    textColor: "{colors.on-signal}"
  module-on-dark:
    backgroundColor: "{colors.dark.ink}"
    textColor: "{colors.dark.on-ink}"
  module-detail:
    backgroundColor: "{colors.light.module}"
    textColor: "{colors.light.soft}"
    typography: "{typography.mac.detail}"
  module-detail-dark:
    backgroundColor: "{colors.dark.module}"
    textColor: "{colors.dark.soft}"
  page:
    backgroundColor: "{colors.light.surface}"
    textColor: "{colors.light.soft}"
    typography: "{typography.mac.body}"
  page-dark:
    backgroundColor: "{colors.dark.surface}"
    textColor: "{colors.dark.soft}"
  inset:
    backgroundColor: "{colors.light.inset}"
    textColor: "{colors.light.soft}"
    rounded: "{rounded.inner}"
  inset-dark:
    backgroundColor: "{colors.dark.inset}"
    textColor: "{colors.dark.soft}"
  button-solid:
    backgroundColor: "{colors.primary}"
    textColor: "{colors.on-primary}"
    typography: "{typography.mac.name}"
    rounded: "{rounded.button-mac}"
    height: "{spacing.target-mac}"
    padding: "{spacing.edge}"
  button-quiet:
    backgroundColor: "{colors.light.inset}"
    textColor: "{colors.light.ink}"
    rounded: "{rounded.button-mac}"
    height: "{spacing.target-mac}"
  button-critical:
    backgroundColor: "{colors.signal}"
    textColor: "{colors.on-signal}"
    typography: "{typography.mac.name}"
    rounded: "{rounded.module}"
  bubble-sent:
    backgroundColor: "{colors.light.ink}"
    textColor: "{colors.light.on-ink}"
    typography: "{typography.mac.body}"
    rounded: "{rounded.module}"
  bubble-received:
    backgroundColor: "{colors.light.module}"
    textColor: "{colors.light.ink}"
    rounded: "{rounded.module}"
  alert-text:
    backgroundColor: "{colors.light.module}"
    textColor: "{colors.light.signal-text}"
  alert-text-page:
    backgroundColor: "{colors.light.surface}"
    textColor: "{colors.light.signal-text}"
  alert-text-dark:
    backgroundColor: "{colors.dark.module}"
    textColor: "{colors.dark.signal-text}"
  alert-text-inset-dark:
    backgroundColor: "{colors.dark.inset}"
    textColor: "{colors.dark.signal-text}"
  hairline:
    backgroundColor: "{colors.light.line}"
    height: 1px
  hairline-dark:
    backgroundColor: "{colors.dark.line}"
    height: 1px
  switch-off:
    backgroundColor: "{colors.light.edge}"
    height: 20px
  switch-off-dark:
    backgroundColor: "{colors.dark.edge}"
    height: 20px
---

# AnyPhone

## Overview

AnyPhone is a tool. People look at it for two seconds, act once, and go back to work. It earns trust by
being familiar: controls look and behave the way people already know, and nothing is there to be admired.
**Device class:** desktop first (menu bar panel and window), with a phone app that is opened a few times
in its life. **Primary flow:** glance, act once, leave.

**One signature: the single solid action.** Everything is quiet ink on a warm or black ground, and on
each screen exactly one thing is solid ink: what most people came for. On the phone's page that is
*Show Screen*.

## Colors

Two modes, each drawn for itself: true black, so an OLED screen switches those pixels off, and a warm
off-white, so the daytime window does not glare. **Colour is an event.** There is one, **signal**, for
what is live (screen, camera, microphone, ringing), what failed, a low battery, and a press that ends a
call or deletes something. It always comes with a word or a symbol.

- **Module** is one step lighter than the page, **inset** one step into it. The label carries the
  meaning; at 1.1:1 the edge does not have to be seen.
- **Line** orders rows. **Edge** (3:1 or more) draws what must be found without a label: an empty
  field, a switch that is off.
- **Soft** is the second and last text colour.

## Typography

Three layers. **Bold** names things, **regular** describes them, and the **fixed-width** face is only
for amounts that are compared down a column: times, sizes, percentages. Words are never set in it.
Numbers that tick use figures of equal width. Other scripts fall back to the system's own type.
Nothing is smaller than 12 on the Mac or 13 on the phone. The pairing number is the only large type: it
is read across a table.

## Layout

**One grid.** Cells of at least 72 with a gap of 8; four cells make a block. Where there is room, two
blocks stand side by side with 24 between them, otherwise below each other. Every row is full: a block
has four tiles, or one thing as wide as four. Blocks in a row begin and end on the same lines.

**Group, then name.** What belongs together is close (8), what does not is apart (24), and each group
has a short heading, nearer to its own content than to the one above. Symbol and label are centred in a
tile; text that is read is aligned left.

**One row.** Messages, calls, notifications, clipboard, widgets and what is new are all the same row:
picture (36), one column of words, the time at its right end, then what can be done. Everything that is
read begins on one line down the whole page, and so does everything below it: text, progress, buttons.
Nothing jumps back under the picture. All times end on one line.

**One margin.** The name of a page, its rows, its tiles and its last symbol begin and end on the same
two lines. A bare symbol is hit 32 wide but its drawing ends on the margin; a selected row's ground
reaches 8 beyond it, so that the words inside stay in line.

Everything sits on 4 and 8: 16 inside a module, 16 at the edge of panel and phone, 24 around a page (16
where the window is narrow). Tiles and lists are at most 1200 wide and in the middle of their pane;
running text is at most 560. The sidebar keeps its words in every window. Below 560 a conversation takes
the place of the list. Targets are at least 32 on the Mac, 48 on the phone, and 56 to 88 for what is
pressed often. Nothing ever scrolls sideways.

## Elevation & Depth

Tone, not shadow. No gradients, no glass, no card inside a card. Only what floats over other apps, the
call card, carries the system's own window shadow; a sheet on the phone dims what is behind it.

## Shapes

Three radii: 16 for modules and bubbles, 8 for what lies inside one, fully round for buttons with words.
Lines are one point, focus rings two.

## Motion & Micro-interaction

Short, and only to show a change of state. What is pressed gives way at once (100 ms, ease-out) and
comes back on a spring (response 0.3, no overshoot) from wherever it is. What the app shows by itself
enters in 200 ms with ease-out and leaves in 120. Only what was thrown may overshoot a little (damping
0.8). Nothing loops. With Reduce Motion there is only a change of tone.

## Voice & Content Strategy

Short words. Buttons say what happens. On the Mac title-style capitals, on the phone sentence case. One
name per thing. An error says what happened and what to do next, and stays until it is dealt with. An
empty page says what will appear there and offers the way. What was typed stays: a half-written message
waits in its conversation.

## Components

- **Tile:** symbol over label, centred. On: ink and ground change places. Live: signal.
- **Row:** symbol or picture, name, one line of detail, and what can be done at the right end. Rows of
  one group share a module, with hairlines between them.
- **Switch, slider, progress, segmented choice:** the shapes the platform uses, in ink.
- **Every control has its states:** default, hover, pressed, disabled (and why), keyboard focus (a
  2-point ring, 2 points outside).
- **Loading:** grey shapes where the content will be, not a spinner in the middle.
- **Removing** something for good asks first.
- **Keyboard:** Tab stops once at each block, the arrow keys walk through it, Return or Space presses.
  The ring marks one thing at a time, and only once someone uses Tab or an arrow key; the next click
  takes it away.
- **A question** covers what lies below it: neither the keyboard nor a screen reader gets there.

## Do's and Don'ts

- Do make the one likely action obvious; keep the others equal and quiet.
- Do fill rows. If one thing is missing, its neighbour takes the room or says what will be there.
- Do put state into tone, symbol and word together.
- Don't use signal to decorate, or a second colour for anything.
- Don't decorate at all: no patterns, no ornaments, no made-up controls.
- Don't animate what happens many times an hour.

## Where the rules come from

| Rule | Evidence |
|---|---|
| Groups with names, and edges that line up | Good grouping and good alignment meant shorter searches and higher preference (Parush, Nadir and Shtub, 1998, *Int. J. of Human-Computer Interaction* 10(4); summary at humanfactors.com/newsletters/web_page_design.asp) |
| Familiar and simple rather than original | People judge within 50 ms, and like what looks both simple and familiar best (Tuch and others, 2012, *Int. J. of Human-Computer Studies* 70(11); research.google/pubs/pub38315) |
| What matters stands at the left, names are bold | Eyes run down the left edge and from heading to heading (Nielsen Norman Group, eye tracking: nngroup.com/articles/layer-cake-pattern-scanning) |
| Symbols always with their word | Few symbols are recognised by everyone; labels should not wait for the pointer (nngroup.com/articles/icon-usability) |
| 56 to 88 high for what the thumb presses | 9.2 to 9.6 mm were enough for one thumb without more errors (Parhi, Karlson and Bederson, 2006, *MobileHCI*) |
| Buttons with corners of 8 and 12, not capsules | Larger replications found little or no effect of rounder buttons on clicks ([Power Analysis is Essential, 2026](https://arxiv.org/abs/2512.24521)), so the shape follows the tiles around it |
| Follows the system's light and dark, never smaller type in the dark | Dark on light is read better, the more so the smaller the type (Piepenbrock, Mayr and Buchner, 2013 and 2014, *Ergonomics*) |

One study disagrees on a point worth keeping in mind: strictly even rows can make the *place* of a thing
harder to remember (arxiv.org/abs/2308.12201). So every group has its own name and its own place, and
tiles never change their order.

Sizes, contrast and platform behaviour follow Apple's Human Interface Guidelines and Material Design. The
rest was checked against widely used interface guides: one main action, grouping before containers,
complete states, evidence from the rendered screen.
