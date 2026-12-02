# Publishing PhoneBridge on GitHub

The `main` branch contains the Android projects, desktop sources, Quickshell bar, build tools and documentation. A release attaches three signed APKs and one installable Linux archive to the tag for the matching source commit.

## Push the source

Create an empty GitHub repository under the account you want to use. Leave its README, license and .gitignore options unchecked so the first push can use the local commit. From this folder, replace `OWNER` and `REPOSITORY` with that repository’s details.

```sh
git remote add origin https://github.com/OWNER/REPOSITORY.git
git push -u origin main
```

Git excludes local builds, signing keys, verification captures, the `releases/` archive and the original `*.bundle` history backups. Use a Git push for the source. Dragging the whole working folder into a browser upload would bypass those exclusions. No project-wide license has been selected. Review the notices for bundled components and assets before public distribution, including the [Quickshell Overview credits](quickshell/overview/README.md#credits).

## Prepare the downloads

In the original working folder, the current builds are in `releases/`. Run this from the repository root to collect the four files and verify their copies.

```sh
python3 packaging/prepare-release.py
(cd dist/github-release/assets && sha256sum -c ../SHA256SUMS)
```

Upload **only the four files in `dist/github-release/assets/`**. The checksum list sits one directory above them for pasting into the release notes. The preparation command works offline, ignores old builds and leaves the originals in place. When the input folder has a `SHA256SUMS` file, all four builds must match it. Repeating the command with identical files is safe.

For another version or a fresh clone, follow the [build instructions](README.md#build-from-source). Put the signed APKs and the Linux package in a local directory with the four names below. For example, run `python3 packaging/prepare-release.py build/installers dist/next-release` to prepare them in a separate directory.

| Asset filename | Built from |
| --- | --- |
| `PhoneBridge-Phone.apk` | `phonebridge-phone/app` |
| `PhoneBridge-Companion.apk` | `phonebridge/app` |
| `PhoneBridge-Share.apk` | `phonebridge/share` |
| `PhoneBridge-Desktop-linux-x86_64.tar.gz` | `phonebridge/backend`, `quickshell` and the desktop packaging script |

For a stable release, sign all three APKs with one production key you control. Keep the keystore and its passwords outside the repository. Verify each final APK with `apksigner verify --print-certs FILE.apk` and compare the SHA-256 certificate fingerprints. The [initial preview notes](docs/releases/initial-preview.md) describe the existing development-signed files. Update the notes and checksums whenever the builds change.

## Create the release

1. In GitHub, open **Releases → Draft a new release**. Select the tag for the source commit that produced the builds, or create one at that commit. For the existing files, `v1.5.0-preview.1` is a suggested tag.
2. For the first preview, paste the [prepared release notes](docs/releases/initial-preview.md) and select **Set as a pre-release**. For later builds, describe the changes, signing identity and checksums for that version.
3. Attach the three APKs and the desktop archive from the prepared `assets/` directory. Save the draft, check the tag and filenames, then publish when ready. GitHub also supplies source ZIP and tarball links for the tag automatically. [About GitHub Releases](https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases)

If you use the GitHub CLI, these commands create the same initial draft after the source has been pushed. Run them at the matching source commit. The explicit filenames keep the checksum list and archives of previous builds out of the upload.

```sh
git tag -a v1.5.0-preview.1 -m "PhoneBridge developer preview"
git push origin refs/tags/v1.5.0-preview.1
gh release create v1.5.0-preview.1 --verify-tag --draft --prerelease \
  --title "PhoneBridge developer preview" --notes-file docs/releases/initial-preview.md \
  dist/github-release/assets/PhoneBridge-Phone.apk \
  dist/github-release/assets/PhoneBridge-Companion.apk \
  dist/github-release/assets/PhoneBridge-Share.apk \
  dist/github-release/assets/PhoneBridge-Desktop-linux-x86_64.tar.gz
```

The [GitHub CLI manual](https://cli.github.com/manual/gh_release_create) covers draft releases and tag verification.
