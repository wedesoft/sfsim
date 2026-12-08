---
layout: home
title: Home
permalink: /
---

[![sfsim header image](sfsim.jpg)][1]

[sfsim][1] is a realistic, free and open-source 3D space flight simulator currently in development.
Pilot an advanced single-stage-to-orbit (SSTO) spacecraft from the launch pad to orbit and back.
The simulator features a true-to-scale Earth built with NOAA elevation data, NASA celestial positions for the Earth and Sun, and procedurally generated volumetric clouds.

The [sfsim Playtest is available now on Steam][3] - download it and try it out today!

## The Mission Loop

### Take off
Blast off from the launch pad and gradually pitch over to build horizontal speed while climbing to orbital altitude.
Make sure you don't lose too much energy to air friction or plunge back into the atmosphere.

<div class="video-container">
<video src="/sfsim/pics/launch.mp4" autoplay loop playsinline></video>
</div>

### Orbit the planet
Perform a controlled burn for orbital insertion, aiming for a nearly circular orbit safely above the atmosphere.
Get the angle or speed wrong, and you risk an unplanned reentry - or burning up.

<div class="video-container">
<video src="/sfsim/pics/rcs.mp4" autoplay loop playsinline></video>
</div>

### Perform reentry
Execute a deorbit burn and a controlled descent to hit your target landing site.
Miscalculate your trajectory, and you'll end up ditching in the ocean or overheating on reentry.

<div class="video-container">
<video src="/sfsim/pics/reentry.mp4" autoplay loop playsinline></video>
</div>

### Land back on Earth
Line up with the runway, deploy your landing gear, and touch down.
Apply the brakes, come to a standstill, and celebrate a successful mission.
Don't touch down too fast, or you might break the landing gear.
Also don't touch down too late, or you will run out of runway.

<div class="video-container">
<video src="/sfsim/pics/landing.mp4" autoplay loop playsinline></video>
</div>

## About the Project

Building a 3D space flight simulator has been a lifelong goal of mine.
As a kid, I coded several 2D space sims on an Atari ST.
Years later, discovering Orbiter 2016 inspired me to build a free and open-source simulator of my own.
After a few early experiments, I committed to sfsim in 2020, tackling the hardest technical challenges first.
Because this is a solo passion project developed in my spare time, updates take time - but I hope to release a demo soon.

Wishlist it on Steam to get notified when it releases:

<div class="iframe-container">
<iframe src="https://store.steampowered.com/widget/3687560/" frameborder="0"></iframe>
</div>

### Playtest & Safety Info

* Please check the hardware requirements on the Steam page before downloading.
* Visit the [support]({{ '/support/' | relative_url }}) page if you need help with the playtest.
* [**Security Note:** Official binary releases are distributed **strictly through Steam**. Do not download sfsim binaries from third-party sources.][3]

{% include youtube.html id="xDl24SQ_QuE" %}

The beautiful music used in the trailer was made by [The Orchestra Tsumugi][4].

<!-- The beautiful ambient music used in the trailer was made by [Andrewkn][2]! -->

# News

[1]: https://wedesoft.github.io/sfsim/
[2]: https://freesound.org/people/Andrewkn/
[3]: https://store.steampowered.com/app/3687560/sfsim/
[4]: https://www.classicals.de/strauss-2-blue-danube
