# Publishing PhoneBridge on GitHub

The `main` branch contains the Android projects, desktop sources, Quickshell bar, build tools and documentation. The example below covers the three APKs and Linux archive from the 1.9 preview. For releases with the standalone webcam, place the signed `PhoneBridge-Webcam.apk` in the input directory. The release preparer includes it in the assets and checksums. Attach it alongside the other APKs.

## Push the source

From a checkout of [PhoneBridge](https://github.com/ygyciyciytciyc/PhoneBridge), check that the source changes you want are committed on `main`, then push that branch.

```sh
git status --short --branch
git push origin main
```

Git excludes local builds, signing keys, verification captures, the `releases/` archive and the original `*.bundle` history backups. Use a Git push for the source. Dragging the whole working folder into a browser upload would bypass those exclusions. The repository includes the [GNU General Public License, version 3](LICENSE). Review the notices for bundled components and assets before public distribution, including the [Quickshell Overview credits](quickshell/overview/README.md#credits).

## Prepare the downloads

In the original working folder, the current builds are in `releases/`. From the repository root, collect the four files in a directory named for the release tag and verify their copies.

```sh
tag=v1.9.0-preview.1
python3 packaging/prepare-release.py releases "dist/$tag"
(cd "dist/$tag/assets" && sha256sum -c ../SHA256SUMS)
```

Upload **only the four files in the new tag's `assets/` directory**. The checksum list sits one directory above them for pasting into the release notes. The preparation command works offline, ignores old builds and leaves the originals in place. When the input folder has a `SHA256SUMS` file, all four builds must match it. Repeating the command with identical files is safe.

For another version or a fresh clone, follow the [build instructions](README.md#build-from-source). Put the signed APKs and the Linux package in a local directory with the four names below. For example, run `python3 packaging/prepare-release.py build/installers dist/next-release` to prepare them in a separate directory.

| Asset filename | Built from |
| --- | --- |
| `PhoneBridge-Phone.apk` | `phonebridge-phone/app` |
| `PhoneBridge-Companion.apk` | `phonebridge/app` |
| `PhoneBridge-Share.apk` | `phonebridge/share` |
| `PhoneBridge-Desktop-linux-x86_64.tar.gz` | `phonebridge/backend`, `desktop`, `quickshell` and the desktop packaging script |

For a stable release, sign all three APKs with one production key you control. Keep the keystore and its passwords outside the repository. Verify each final APK with `apksigner verify --print-certs FILE.apk` and compare the SHA-256 certificate fingerprints. Each preview records its development certificate and file checksums. [1.9.0 preview](docs/releases/1.9.0-preview.md) · [1.8.1 preview](docs/releases/1.8.1-preview.md) · [1.8 preview](docs/releases/1.8-preview.md) · [Initial preview](docs/releases/initial-preview.md)

## Create the release

1. In GitHub, open **Releases → Draft a new release**. Use a new tag at the source commit that produced the builds. Preserve earlier tags and downloads.
2. Paste the release notes for that tag, including the versions, signing identity and checksums. Select **Set as a pre-release** for development-signed previews.
3. Attach the three APKs and the desktop archive from the prepared `assets/` directory. Save the draft, check the tag and filenames, then publish when ready. GitHub also supplies source ZIP and tarball links for the tag automatically. [About GitHub Releases](https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases)

For the GitHub CLI, this example uses the 1.9.0 preview tag and notes. Substitute a fresh tag and a new notes file for each subsequent release. Run at the matching source commit after pushing it to `main`.

```sh
tag=v1.9.0-preview.1
git tag -a "$tag" -m "PhoneBridge 1.9.0 developer preview"
git push origin "refs/tags/$tag"
gh release create "$tag" --verify-tag --draft --prerelease \
  --title "PhoneBridge 1.9.0 developer preview" --notes-file docs/releases/1.9.0-preview.md \
  "dist/$tag/assets/PhoneBridge-Phone.apk" \
  "dist/$tag/assets/PhoneBridge-Companion.apk" \
  "dist/$tag/assets/PhoneBridge-Share.apk" \
  "dist/$tag/assets/PhoneBridge-Desktop-linux-x86_64.tar.gz"
```

The [GitHub CLI manual](https://cli.github.com/manual/gh_release_create) covers draft releases and tag verification.
