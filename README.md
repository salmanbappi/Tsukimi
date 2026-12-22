<div align="center">

<h1>Tsukimi (月見)</h1>

<p><strong>A free, open-source Android manga reader with built-in online sources, AI translation, and Anime4K upscaling.</strong></p>

<p>
  <a href="https://github.com/salmanbappi/Tsukimi/releases/latest">
    <img src="https://img.shields.io/github/v/release/salmanbappi/Tsukimi?style=for-the-badge&color=2d6a4f&label=Stable" alt="Latest Stable Release" />
  </a>
  <a href="https://github.com/salmanbappi/tsukimi-preview/releases/latest">
    <img src="https://img.shields.io/github/v/release/salmanbappi/tsukimi-preview?style=for-the-badge&color=457b9d&label=Preview" alt="Latest Preview Release" />
  </a>
  <a href="https://github.com/salmanbappi/Tsukimi/blob/devel/LICENSE">
    <img src="https://img.shields.io/github/license/salmanbappi/Tsukimi?style=for-the-badge&color=6c757d" alt="License" />
  </a>
</p>

<p>
  <img src="https://img.shields.io/badge/Android-6.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 6.0+" />
  <a href="https://discord.gg/FZdAg85V5F">
    <img src="https://img.shields.io/discord/1584852387724656844?style=flat-square&color=5865f2&label=Discord&logo=discord&logoColor=white" alt="Discord" />
  </a>
  <a href="#features">Features</a> &bull;
  <a href="#downloads">Downloads</a> &bull;
  <a href="#screenshots">Screenshots</a> &bull;
  <a href="#building-from-source">Build</a> &bull;
  <a href="#contributing">Contribute</a>
</p>

</div>

---

## About

**Tsukimi** is an enhanced fork of [Kotatsu-Redo](https://github.com/Kotatsu-Redo/Kotatsu-Redo) designed to deliver a refined, high-performance manga reading experience on Android—combining 900+ online sources with on-device reading tools, AI-powered translation, and GPU-friendly image upscaling.

## Features

<table>
  <tr>
    <td width="50%" valign="top">
      <h3>Reader &amp; Visual Enhancements</h3>
      <ul>
        <li><strong>AI Translation Overlay:</strong> Multi-provider auto model discovery, batched DeepL support, ML Kit furigana/manga normalization, image-first vision localization, and smart speech-bubble fitting</li>
        <li><strong>Anime4K v2 Upscaling:</strong> Tiled upscaler with disk caching and Material wavy progress indicators</li>
        <li><strong>Reading Modes:</strong> Standard, right-to-left, vertical, Webtoon, and bidirectional auto mode</li>
        <li><strong>Fine-Grained Controls:</strong> Adjustable zoom, gaps, cropping, gestures, volume-key paging, and an e-ink mode</li>
      </ul>
    </td>
    <td width="50%" valign="top">
      <h3>Sources &amp; Discovery</h3>
      <ul>
        <li><strong>900+ Online Sources:</strong> Powered by <a href="https://github.com/Kotatsu-Redo/kotatsu-parsers-redo">kotatsu-parsers-redo</a> with presets, pinning, and automatic mirror switching</li>
        <li><strong>Global Search:</strong> Search across all sources at once by title, author, or genre, ranked by reliability</li>
        <li><strong>Alternatives &amp; Migration:</strong> Find the same series on other sources and carry over your reading progress</li>
        <li><strong>Recommendations &amp; Feed:</strong> New chapter checks, updates feed, genre-filtered recommendations, and optional auto-download</li>
      </ul>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <h3>Library, Sync &amp; Tracking</h3>
      <ul>
        <li><strong>Organization:</strong> Custom categories, reading history, bookmarks, and incognito mode</li>
        <li><strong>Offline Reading:</strong> Download manga (CBZ or folders) and open local CBZ/ZIP archives</li>
        <li><strong>Sync &amp; Backups:</strong> Cross-device sync (self-hostable), plus scheduled automatic backups to local storage or Telegram</li>
        <li><strong>Trackers &amp; Stats:</strong> AniList, MyAnimeList, Kitsu, Shikimori, Discord Rich Presence, reading statistics, and home screen widgets</li>
      </ul>
    </td>
    <td width="50%" valign="top">
      <h3>Design, Privacy &amp; Network</h3>
      <ul>
        <li><strong>Crafted UI:</strong> 3-layer sumi-e cold-launch animation, Material You dynamic theming, pure black dark theme, and adaptive layouts for phones, tablets, and desktop</li>
        <li><strong>Opt-In Community:</strong> Comments, ratings, and shared source reliability using a local device key (no email or password required)</li>
        <li><strong>Network Tools:</strong> Proxy, DNS over HTTPS, image proxy, and built-in CloudFlare handling</li>
        <li><strong>Security:</strong> Password or fingerprint app lock and screenshot protection</li>
      </ul>
    </td>
  </tr>
</table>

## Downloads

| Channel | Description | Package | Link |
| :--- | :--- | :--- | :--- |
| **Stable** | Recommended builds for everyday reading | `com.tsukimi.app` | [Releases](https://github.com/salmanbappi/Tsukimi/releases/latest) |
| **Preview** | Bleeding-edge builds from the `preview` branch | `com.tsukimi.app.nightly` | [Preview Releases](https://github.com/salmanbappi/tsukimi-preview/releases/latest) |

> Both channels can be installed side by side on the same device. Requires **Android 6.0 (API 23)** or newer.

## Screenshots

### Phone

<div align="center">
  <img src="./metadata/en-US/images/phoneScreenshots/1.png" alt="Phone screenshot 1" width="220" />
  <img src="./metadata/en-US/images/phoneScreenshots/2.png" alt="Phone screenshot 2" width="220" />
  <img src="./metadata/en-US/images/phoneScreenshots/3.png" alt="Phone screenshot 3" width="220" />
  <br />
  <img src="./metadata/en-US/images/phoneScreenshots/4.png" alt="Phone screenshot 4" width="220" />
  <img src="./metadata/en-US/images/phoneScreenshots/5.png" alt="Phone screenshot 5" width="220" />
  <img src="./metadata/en-US/images/phoneScreenshots/6.png" alt="Phone screenshot 6" width="220" />
</div>

### Tablet

<div align="center">
  <img src="./metadata/en-US/images/tenInchScreenshots/1.png" alt="Tablet screenshot 1" width="400" />
  <img src="./metadata/en-US/images/tenInchScreenshots/2.png" alt="Tablet screenshot 2" width="400" />
</div>

## Building from Source

```bash
git clone https://github.com/salmanbappi/Tsukimi.git
cd Tsukimi
./gradlew assembleDebug
```

- Requires **JDK 17** and Android SDK matching `compileSdk` in `app/build.gradle`.
- Build variants: `assembleDebug` (Dev), `assembleNightly` (Preview), `assembleRelease` (Stable).

## Contributing

Pull requests, bug reports, and feature suggestions are warmly welcome. Please review [CONTRIBUTING.md](./CONTRIBUTING.md) before opening a pull request.

- **Source code:** [salmanbappi/Tsukimi](https://github.com/salmanbappi/Tsukimi)
- **Upstream lineage:** [Kotatsu-Redo](https://github.com/Kotatsu-Redo/Kotatsu-Redo) &bull; [kotatsu-parsers-redo](https://github.com/Kotatsu-Redo/kotatsu-parsers-redo)
- **Community:** [Discord](https://discord.gg/FZdAg85V5F)

## License

[![GNU GPLv3](https://www.gnu.org/graphics/gplv3-127x51.png)](https://www.gnu.org/licenses/gpl-3.0.en.html)

Tsukimi is licensed under the **GNU General Public License v3.0**. You may copy, distribute, and modify the software provided that changes and dates are tracked in source files and any derivative work is also released under GPLv3 with build and installation instructions.

<details>
<summary><strong>DMCA Disclaimer</strong></summary>

<p>The developers of this application have no affiliation with the content available in the app and do not store or distribute any content. This application functions as a web browser; all content accessible through it is publicly available on the Internet. All DMCA takedown requests should be directed to the owners of the respective websites hosting the content.</p>

</details>
