# Third-Party Notices

AeroLoc itself is licensed under the GNU General Public License v3.0 (see [LICENSE](LICENSE)), Copyright (C) 2026 Tomorisuki2333.

AeroLoc uses the following third-party components. Each keeps its own license and copyright; the full texts are available in the linked upstream repositories and, for the components listed in the APK, under `META-INF/` inside the APK.

| Component | Use | License | Upstream |
|---|---|---|---|
| libxposed API 102 | Modern Xposed module API (compileOnly) | Apache-2.0 | https://github.com/libxposed/api |
| libxposed service 102 | Module <-> framework service, RemotePreferences (bundled) | Apache-2.0 | https://github.com/libxposed/service |
| COUI-Kit 17.0.1 (coui, coui-material3, coui-icons) | ColorOS-style Compose UI (bundled) | MPL-2.0 | https://github.com/ItosEO/COUI-Kit |
| Leaflet 1.9.4 | In-app map picker (bundled in `app/src/main/assets/leaflet`) | BSD-2-Clause, Copyright (c) 2010-2026 Volodymyr Agafonkin, (c) 2010-2011 CloudMade | https://leafletjs.com/ |
| AndroidX (Compose UI/Foundation/Material3/Animation, Core KTX, Activity, Lifecycle, WebKit, DynamicAnimation) | App framework (bundled) | Apache-2.0 | https://developer.android.com/jetpack/androidx |
| Kotlin standard library, kotlinx.coroutines | Language runtime (bundled) | Apache-2.0 | https://github.com/JetBrains/kotlin, https://github.com/Kotlin/kotlinx.coroutines |
| JUnit 4 / org.json / kotlinx-coroutines-test | Unit tests only, not shipped | JUnit: EPL-1.0; org.json: see https://github.com/stleary/JSON-java; coroutines-test: Apache-2.0 | - |

## Notes

- **License compatibility.** Apache-2.0 (version 2.0), BSD-2-Clause and MPL-2.0 are all compatible with distribution as part of a work licensed under GPL-3.0. MPL-2.0 covers only COUI-Kit's own source files (file-level copyleft); AeroLoc's code is a separate larger work.
- **COUI-Kit bundled materials.** COUI-Kit's NOTICE states that some of its resources are not MPL-2.0: Skia code under the BSD 3-clause license (Google), AndroidX icon paths under Apache-2.0, and some ColorOS-derived icons and images whose original-vendor rights are reserved. Those remain under their own terms; see https://github.com/ItosEO/COUI-Kit/blob/main/NOTICE.
- **Map data.** OpenStreetMap (ODbL), AMap (Gaode), Tencent Map and Baidu Map tiles, plus the Nominatim / AMap / Tencent / Baidu WebService search APIs, are fetched over the network at runtime and are not distributed with AeroLoc; follow their respective usage policies. User-supplied API keys are stored only in the app's local preferences and are never committed to the repository.
- Test-only dependencies are not part of the distributed APK.
