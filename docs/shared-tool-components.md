# Shared tool components (experimental)

The existing Go components.Store owns publication and active indexes. OpenCode retains its single-executable layout; Node LTS and Go stable ARM64 Linux bundles retain their publisher bin/lib/include/pkg layout. Official HTTPS checksum metadata is verified before extraction; no downloaded setup scripts run. The APK's verified Go binary is reused (or extracted outside Termux), and its local component-tool subcommand runs through the existing Rust supervisor. The settings page installs, updates, cancels and displays active versions.

Crest independent glibc sessions receive version-specific read-only bind arguments and PATH entries for both PTY and stdio. Interactive managed shells are non-login so system profile scripts do not replace the initial PATH. Existing sessions retain their release paths. Alpine/musl, native Android, Termux, rooted chroot and PRoot are not given these glibc bundles. PRoot read-only bind semantics are not established. This does not change Agent default runtime or guarantee an Agent running elsewhere uses managed tools. The bind policy is not an Android security boundary.

Before expansion, compile the APK and verify official downloads, npm symlinks, Go GOROOT and subprocesses, cross-distribution reuse, agent PATH and real tasks on Android. SDK, NDK and Android build adaptation are not migrated yet. Installed-version switching, deactivation and logical file size accounting are available. Physical removal remains pending session reference tracking. Old releases are retained so updating does not break a running session.

## Ownership and launch binding

The component store belongs to the app and is a sibling of usr, home and linux-runtimes, not a directory inside a guest. Downloading a tool must not run a guest installer or copy it into a terminal. The runtime resolves a single immutable binding at launch. Only the chosen release directory is mapped at /opt/agclio/tools/<tool>; PATH points at its bin. Existing sessions keep their version, and a new session sees the active version. The app's index and unrelated components are not mapped. A terminal is only a consumer of that binding, as are noninteractive launchers. PRoot and incompatible ABI targets deliberately have no injected paths until their mount and compatibility contract is validated. Ordinary package-manager dependencies remain local to the guest. The ownership rule applies to future tools and Agent launches; currently only the independent Crest launch path consumes the binding. App data deletion still removes app-owned components.

## Portable catalog

Node LTS and Go stable retain official checksum discovery. Bun, Astral standalone Python 3.12 (not a python.org binary), Adoptium Temurin JDK 21, ripgrep, jq and fd use allowlisted upstream GitHub release assets and require the release's SHA-256 digest. No remote installation scripts run. The installer supports tar.gz bundles, a single executable inside Bun ZIP, and a raw jq binary. All tools use the same app-owned store and automatic bind planner. Python uses the real python3.12 executable for presence checks, retaining upstream aliases and libraries. JDK sets JAVA_HOME only in a compatible mounted session. Android SDK/NDK remain pending verified portable distribution/dependency work. These additions do not establish successful installation or launch on Android until validated.

The same catalog also supports upstream uv, CMake, Ninja and architecture-independent Gradle binary releases; Gradle ZIP extraction preserves the distribution layout and rejects links and unsafe paths. The settings list is grouped and scrollable. Gradle/JDK/CMake/Ninja do not by themselves restore Android SDK, NDK or ARM64 aapt2. Git is now provided by the GitHub Desktop Dugite project, not by git-scm.org itself.

## Git

Use desktop/dugite-native's ARM64 Ubuntu release archive with the GitHub release SHA-256 digest. The packaging source uses tar -C DESTINATION ., so the verified archive is extracted at the component release root. Keep Git, helpers, LFS, templates, and CA bundle together. Inject GIT_EXEC_PATH, GIT_TEMPLATE_DIR, and GIT_SSL_CAINFO into the same guest launch as the matching version of git. Do not adopt the Desktop gitconfig or overwrite user credentials. Dugite is a reduced application Git distribution (no Perl GUI, SVN, or server-side programs); the system Git can still be installed where those features are required. Network operations and SSH, credential handling, symlinks, and child execution require device verification before claiming full parity.

## Rust

Download the official stable rustc, cargo and host rust-std tar.gz packages from static.rust-lang.org. All three share one version and a combined checksum identity; installation publishes only after all packages are verified and merged. The release contains bin, lib and the host standard library; neither rustup nor install.sh is required. The official manifest determines the version, not arbitrary remote URLs. A guest still requires a compatible linker, native development headers and any project-specific targets; these are not bundled. Rust compilation and Cargo dependency fetching on Android require device verification.

## Android development (partial)

The Android group adds native AOSP ARM64 rebuilds from Commit451/android-arm-build-tools. The four release assets aapt2, aidl, zipalign and split-select are checksum-verified and published atomically under one release. This is not a full Android SDK, does not accept SDK licenses, does not inject ANDROID_HOME or silently modify Gradle configuration. Full builds still require official SDK platforms, Java parts, Android Gradle Plugin aapt2 override and the NDK's compatible compiler/sysroot. Upstream rebuilds are third-party, not Google-signed binaries. Device acceptance and license review remain required.

## Management

The tool page shows installed releases, their logical regular-file sizes (not allocated disk blocks), the selected version, download byte counts per archive, and per-tool install/update/cancel. Inventory avoids following symlinks and runs on IO. Select an already installed verified release by atomically changing the same active index used by Go components.Store; deactivation removes only that index. Neither operation deletes files or changes an existing session. Physical uninstall requires the core runtime's session/reference tracking, so it is intentionally not exposed yet. Remote historical release downloads and percentage progress are not implemented.
