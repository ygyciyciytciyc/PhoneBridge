# Publishing PhoneBridge on GitHub

The `main` branch contains the Android projects, desktop sources, Quickshell bar, build tools and documentation. The 2.0.0 beta preview ships four signed APKs and the Linux desktop archive.

## Push the source

From a checkout of [PhoneBridge](https://github.com/ygyciyciytciyc/PhoneBridge), check that the source changes you want are committed on `main`, then push that branch.

```sh
git status --short --branch
git push origin main
```

Git excludes local builds, signing keys, verification captures, the `releases/` archive and the original `*.bundle` history backups. Use a Git push for the source. Dragging the whole working folder into a browser upload would bypass those exclusions. The repository includes the [GNU General Public License, version 3](LICENSE). Review the notices for bundled components and assets before public distribution, including the [Quickshell Overview credits](quickshell/overview/README.md#credits).

## Prepare the downloads

Build the APKs and the Linux archive from the source for the new tag. Sign the APKs and put the five files listed below in a fresh input directory, such as `build/installers/`. From the repository root, collect and verify the downloads. [Build instructions](README.md#build-from-source)

```sh
tag=v2.0.0-beta-preview
python3 packaging/prepare-release.py build/installers "dist/$tag"
(cd "dist/$tag/assets" && sha256sum -c ../SHA256SUMS)
```

Attach the five files from the tag’s `assets/` directory and paste the adjacent `SHA256SUMS` into the release notes. If the input directory contains a checksum list, the preparation command verifies it before copying. Running the command again with identical files is safe.

| Asset filename | Built from |
| --- | --- |
| `PhoneBridge-Phone.apk` | `phonebridge-phone/app` |
| `PhoneBridge-Companion.apk` | `phonebridge/app` |
| `PhoneBridge-Share.apk` | `phonebridge/share` |
| `PhoneBridge-Webcam.apk` | `phonebridge/webcam` |
| `PhoneBridge-Desktop-linux-x86_64.tar.gz` | `phonebridge/backend`, `desktop`, `quickshell` and the desktop packaging script |

For a stable release, sign the APKs with one production key you control. Keep the keystore and its passwords outside the repository. Verify each final APK with `apksigner verify --print-certs FILE.apk` and compare the SHA-256 certificate fingerprints. Each preview records its development certificate and file checksums. [2.0.0 beta preview](docs/releases/2.0.0-beta-preview.md) · [1.9.0 preview](docs/releases/1.9.0-preview.md) · [1.8.1 preview](docs/releases/1.8.1-preview.md) · [1.8 preview](docs/releases/1.8-preview.md) · [Initial preview](docs/releases/initial-preview.md)

## Create the release

1. In GitHub, open **Releases → Draft a new release**. Use a new tag at the source commit that produced the builds. Preserve earlier tags and downloads.
2. Paste the release notes for that tag, including the versions, signing identity and checksums. Select **Set as a pre-release** for development-signed previews.
3. Attach the four APKs and the desktop archive from the prepared `assets/` directory. Save the draft, check the tag, filenames and SHA-256 digests, then publish. GitHub also supplies source ZIP and tarball links. [About GitHub Releases](https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases)

For the GitHub CLI, this example uses the 2.0.0 beta preview tag and notes. Substitute a fresh tag and a new notes file for each subsequent release. Run at the matching source commit after pushing it to `main`.

```sh
tag=v2.0.0-beta-preview
git tag -a "$tag" -m "PhoneBridge 2.0.0 beta preview"
git push origin "refs/tags/$tag"
gh release create "$tag" --verify-tag --draft --prerelease \
  --title "PhoneBridge 2.0.0 beta preview" --notes-file docs/releases/2.0.0-beta-preview.md \
  "dist/$tag/assets/PhoneBridge-Phone.apk" \
  "dist/$tag/assets/PhoneBridge-Companion.apk" \
  "dist/$tag/assets/PhoneBridge-Share.apk" \
  "dist/$tag/assets/PhoneBridge-Webcam.apk" \
  "dist/$tag/assets/PhoneBridge-Desktop-linux-x86_64.tar.gz"
```

The [GitHub CLI manual](https://cli.github.com/manual/gh_release_create) covers draft releases and tag verification.
