# M7 shot list

Generated from `tools/bench/shot_list.json` by `tools/make_shot_list.py`. Edit the JSON file, not this one.

| Session | What | When | About |
|---|---|---|---|
| T | Tuning | Any evening, on a different day from B1, before it | 30 min |
| B1 | Chart at four light levels | Dark room | 75 min |
| B2 | Dynamic range and highlights | Daytime | 30 min |
| B3 | Moving pendulum and handheld | Dark room | 75 min |
| B4 | Astro, covered lens and heat | Clear moonless night, away from lights | 90 min |

## Equipment

Lux meter, ColorChecker, tripod with phone clamp, one lamp (dimmable, or moved to set the lux), black tape and a folded cloth, a small object on a 50 cm string, a board for shade, the printed resolution chart and two printed wedge sheets, a window, and a clear moonless night away from lights.

## Layout

- **Chart wall (T, B1, B3):** the resolution chart (A4, landscape) in the centre of the frame. The ColorChecker taped to its right with a 2 cm gap, top edges level.
- **Wedge scene (WEDGE-CAL, DR):** the two wedge sheets side by side. For DR the lamp stands about 40 cm from the left sheet (at least 1000 lux) and a board shades the right one so that it reads at most 1/64 of the left.
- **Pendulum (GHOST-PHOTO, GHOST-NIGHT):** a small object on a 50 cm string, hung 30 cm in front of the chart, let go from a taped mark 20 cm to the side as the shutter is pressed.

## Session T: Tuning

Any evening, on a different day from B1, before it, about 30 minutes.

Before you start:

1. EdgeCam only; no identification shots are needed. Turn on Keep input burst.
2. Handheld, standing with the lens 100 cm from the chart wall.
3. Room dark except one lamp: curtains closed, screens dimmed and turned away. Lamp at 45 degrees to one side.
4. Lux: hold the meter at the chart centre, facing the camera. Move or dim the lamp until it reads the target within 15%. Read it before and after each setup; if it drifted by more than 10%, repeat the setup.
5. Shoot 4 HDR photos, then 4 Night photos at each light level. No tap to focus or expose. Flash off.

### T50: 50 lux

Handheld, 100 cm. App order: EdgeCam.
Lux to read: 50.
Keep input burst on.

- [ ] EdgeCam | 4 HDR, then 4 Night | 8 photos

### T10: 10 lux

Handheld, 100 cm. App order: EdgeCam.
Lux to read: 10.
Keep input burst on.

- [ ] EdgeCam | 4 HDR, then 4 Night | 8 photos

### T3: 3 lux

Handheld, 100 cm. App order: EdgeCam.
Lux to read: 3.
Keep input burst on.

- [ ] EdgeCam | 4 HDR, then 4 Night | 8 photos

### Lux log, session T

| Setup | Target | Before | After |
|---|---|---|---|
| T50 | 50 | | |
| T10 | 10 | | |
| T3 | 3 | | |

After the last setup:

1. Turn off Keep input burst after the agent has pulled the bursts.

## Session B1: Chart at four light levels

Dark room, about 75 minutes.

Before you start:

1. Print everything at 100% scale. Set stock and GCam to defaults except: JPEG output, watermark off, location off. Write down the GCam port's name, version and configuration, and the ColorChecker's purchase year.
2. EdgeCam: tuned params installed and calibration pushed. Turn on Keep input burst and RAW only where a setup says so.
3. Identification shots: one photo of anything in stock, then one in GCam, then one in EdgeCam, in that order, before the first setup.
4. Phone on the tripod clamp, lens 80 cm from the chart and level with its centre, square to the wall: the chart's four black squares form a rectangle in the viewfinder. Same position for 2x.
5. Room dark except one lamp: curtains closed, screens dimmed and turned away. Lamp at 45 degrees to one side.
6. Lux: hold the meter at the chart centre, facing the camera. Move or dim the lamp until it reads the target within 15%. Read it before and after each setup; if it drifted by more than 10%, repeat the setup.
7. Keep the app order printed for each setup. Wait until an app has saved before its next shot. No tap to focus or expose. Flash off.

### C100-1x: 100 lux

Tripod, 80 cm. App order: EdgeCam, Stock, GCam.
Lux to read: 100.

- [ ] EdgeCam | HDR | 3 photos
- [ ] Stock | Photo | 3 photos
- [ ] GCam | Camera | 3 photos

### C100-2x: 100 lux

Tripod, 80 cm. App order: Stock, GCam, EdgeCam.
Lux to read: 100.
Do not move the phone: zoom in the app only.

- [ ] Stock | Photo, 2x | 3 photos
- [ ] GCam | Camera, 2x | 3 photos
- [ ] EdgeCam | SUPER RES 2x | 3 photos

### C20-photo: 20 lux

Tripod, 80 cm. App order: GCam, EdgeCam, Stock.
Lux to read: 20.

- [ ] GCam | Camera | 3 photos
- [ ] EdgeCam | HDR | 3 photos
- [ ] Stock | Photo | 3 photos

### C5-photo: 5 lux

Tripod, 80 cm. App order: EdgeCam, Stock, GCam.
Lux to read: 5.
If the stock app switches to night by itself, leave it.

- [ ] EdgeCam | HDR | 3 photos
- [ ] Stock | Photo | 3 photos
- [ ] GCam | Camera | 3 photos

### C5-night: 5 lux

Tripod, 80 cm. App order: Stock, GCam, EdgeCam.
Lux to read: 5.

- [ ] Stock | Night Vision | 3 photos
- [ ] GCam | Night Sight | 3 photos
- [ ] EdgeCam | Night | 3 photos

### C1-photo: 1 lux

Tripod, 80 cm. App order: GCam, EdgeCam, Stock.
Lux to read: 1.
If the stock app switches to night by itself, leave it.

- [ ] GCam | Camera | 3 photos
- [ ] EdgeCam | HDR | 3 photos
- [ ] Stock | Photo | 3 photos

### C1-night: 1 lux

Tripod, 80 cm. App order: EdgeCam, Stock, GCam.
Lux to read: 1.
Write down the meter's smallest step.

- [ ] EdgeCam | Night | 3 photos
- [ ] Stock | Night Vision | 3 photos
- [ ] GCam | Night Sight | 3 photos

### Lux log, session B1

| Setup | Target | Before | After |
|---|---|---|---|
| C100-1x | 100 | | |
| C100-2x | 100 | | |
| C20-photo | 20 | | |
| C5-photo | 5 | | |
| C5-night | 5 | | |
| C1-photo | 1 | | |
| C1-night | 1 | | |

After the last setup:

1. Open each app's last photo and check that the chart is in frame and sharp.
2. Tell the agent the session is over so that it can check the counts and pull the photos.

## Session B2: Dynamic range and highlights

Daytime, about 30 minutes.

Before you start:

1. Print everything at 100% scale. Set stock and GCam to defaults except: JPEG output, watermark off, location off. Write down the GCam port's name, version and configuration, and the ColorChecker's purchase year.
2. EdgeCam: tuned params installed and calibration pushed. Turn on Keep input burst and RAW only where a setup says so.
3. Identification shots: one photo of anything in stock, then one in GCam, then one in EdgeCam, in that order, before the first setup.
4. For WEDGE-CAL and DR put up the two wedge sheets as in the layout below; WINDOW needs a window filling about a third of the frame and an unlit room.
5. Lux: hold the meter against the middle of each wedge sheet, facing the camera. Read it before and after each setup; if it drifted by more than 10%, repeat the setup.
6. Keep the app order printed for each setup. Wait until an app has saved before its next shot. No tap to focus or expose. Flash off.

### WEDGE-CAL: one lamp on both wedge sheets, about 200 lux on each

Tripod, 80 cm. App order: EdgeCam.
Lux to read: 200.
Turn RAW on. The light must be even across both sheets.

- [ ] EdgeCam | HDR with RAW on | 2 photos

### DR: left sheet at least 1000 lux, right sheet at most 1/64 of the left

Tripod, 80 cm. App order: Stock, GCam, EdgeCam.
Lux to read: 1000 and 15.
Turn RAW off. Read and give the agent the lux of both sheets.

- [ ] Stock | Photo | 3 photos
- [ ] GCam | Camera | 3 photos
- [ ] EdgeCam | HDR | 3 photos

### WINDOW: daylight through a window, room unlit

Tripod. App order: GCam, EdgeCam, Stock.
The window fills about a third of the frame.

- [ ] GCam | Camera | 3 photos
- [ ] EdgeCam | HDR | 3 photos
- [ ] Stock | Photo | 3 photos

### Lux log, session B2

| Setup | Target | Before | After |
|---|---|---|---|
| WEDGE-CAL | 200 | | |
| DR, bright sheet | 1000 | | |
| DR, dark sheet | 15 | | |

After the last setup:

1. Open each app's last photo and check that the chart is in frame and sharp.
2. Tell the agent the session is over so that it can check the counts and pull the photos.
3. Turn RAW off again.

## Session B3: Moving pendulum and handheld

Dark room, about 75 minutes.

Before you start:

1. Print everything at 100% scale. Set stock and GCam to defaults except: JPEG output, watermark off, location off. Write down the GCam port's name, version and configuration, and the ColorChecker's purchase year.
2. EdgeCam: tuned params installed and calibration pushed. Turn on Keep input burst and RAW only where a setup says so.
3. Identification shots: one photo of anything in stock, then one in GCam, then one in EdgeCam, in that order, before the first setup.
4. Phone on the tripod clamp, lens 80 cm from the chart and level with its centre, square to the wall: the chart's four black squares form a rectangle in the viewfinder. Same position for 2x.
5. Room dark except one lamp: curtains closed, screens dimmed and turned away. Lamp at 45 degrees to one side.
6. Lux: hold the meter at the chart centre, facing the camera. Move or dim the lamp until it reads the target within 15%. Read it before and after each setup; if it drifted by more than 10%, repeat the setup.
7. Keep the app order printed for each setup. Wait until an app has saved before its next shot. No tap to focus or expose. Flash off.
8. Pendulum setups: hold the object at the taped mark and let go when you press the shutter, the same way for every shot.

### GHOST-PHOTO: 100 lux, pendulum

Tripod, 80 cm. App order: EdgeCam, Stock, GCam.
Lux to read: 100.
Pendulum swinging in every shot.

- [ ] EdgeCam | HDR | 10 photos
- [ ] Stock | Photo | 10 photos
- [ ] GCam | Camera | 10 photos

### GHOST-NIGHT: 5 lux, pendulum

Tripod, 80 cm. App order: Stock, GCam, EdgeCam.
Lux to read: 5.
Pendulum swinging in every shot.

- [ ] Stock | Night Vision | 10 photos
- [ ] GCam | Night Sight | 10 photos
- [ ] EdgeCam | Night | 10 photos

### KEEPER: 5 lux, chart wall without the pendulum

Handheld, 80 cm. App order: GCam, EdgeCam, Stock.
Lux to read: 5.
Take the phone off the tripod and stand at about 80 cm. Lower the phone between shots.

- [ ] GCam | Night Sight | 20 photos
- [ ] EdgeCam | Night | 20 photos
- [ ] Stock | Night Vision | 20 photos

### Lux log, session B3

| Setup | Target | Before | After |
|---|---|---|---|
| GHOST-PHOTO | 100 | | |
| GHOST-NIGHT | 5 | | |
| KEEPER | 5 | | |

After the last setup:

1. Open each app's last photo and check that the chart is in frame and sharp.
2. Tell the agent the session is over so that it can check the counts and pull the photos.

## Session B4: Astro, covered lens and heat

Clear moonless night, away from lights, about 90 minutes.

Before you start:

1. Print everything at 100% scale. Set stock and GCam to defaults except: JPEG output, watermark off, location off. Write down the GCam port's name, version and configuration, and the ColorChecker's purchase year.
2. EdgeCam: tuned params installed and calibration pushed. Turn on Keep input burst and RAW only where a setup says so.
3. Identification shots: one photo of anything in stock, then one in GCam, then one in EdgeCam, in that order, before the first setup.
4. No computer is present, so shots are matched to setups by their order: keep exactly to this list and note any extra shot.
5. Thermal log: in EdgeCam open Settings, Camera lab, Thermal, and switch on Thermal log before the first photo of this session and leave it running to the end.
6. Phone on the tripod for the whole session. Wait until an app has saved before its next shot. No tap to focus or expose. Flash off.

### ASTRO-SKY: clear moonless sky, away from lights

Tripod. App order: EdgeCam, Stock, GCam.
Same framing for all three apps.

- [ ] EdgeCam | Astro | 3 photos
- [ ] Stock | Night Vision, longest tripod option | 3 photos
- [ ] GCam | Night Sight (astrophotography) | 3 photos

### ASTRO-CAP: lens covered with black tape and a folded cloth

Tripod. App order: Stock, GCam, EdgeCam.
EdgeCam: Keep input burst on for this shot, off again afterwards.

- [ ] Stock | Night Vision, longest tripod option | 1 photo
- [ ] GCam | Night Sight (astrophotography) | 1 photo
- [ ] EdgeCam | Astro | 1 photo

### THERMAL: sky, continuous captures for 15 minutes per app

Tripod. App order: EdgeCam, Stock, GCam.
Tap Next phase in the thermal log's notification at the start of each app's 15 minutes. Start an app only when the battery temperature shown there is within 2 degrees C of the first app's start. The order is fixed.

- [ ] EdgeCam | Astro | 15 minutes of continuous captures
- [ ] Stock | Night Vision, longest tripod option | 15 minutes of continuous captures
- [ ] GCam | Night Sight (astrophotography) | 15 minutes of continuous captures

After the last setup:

1. Tap Stop in the thermal log's notification.
2. At home, look through the contact sheet with the agent and correct any shot matched to the wrong setup.
