# PhoneBridge sharing verification, 2 December 2026

## One transfer can total 1 TiB

Phone-to-phone Wi-Fi Direct, Bluetooth, desktop sends and receives, and internet continuation all use a combined ceiling of 1,099,511,627,776 bytes. A single file may occupy the entire allowance. The configurable count remains 1 through 2,048, with a default of 256. Updating both ends is necessary for the new byte ceiling. Free space, Android staging, time and the underlying filesystem still constrain real transfers.

On the physical Galaxy S24 FE and S26 Ultra, `TransferSizeDeviceTest` decoded transfer metadata and resume offsets for one file at the limit and a two-file batch summing to the limit. Both phones rejected a file or batch one byte over. On CachyOS the daemon accepted an exactly 1 TiB sparse file, rejected a larger file and rejected a larger combined batch. The Python receiver checked the same boundaries before accepting payload data. No test wrote or transmitted a terabyte.

## Android visual verification

The shared Compose UI used by Companion and standalone Share now has a graphite background, blue radar and actions, outlined device cards, dated transfer history and a sheet for file selection. The screens retain the existing file picker, recipient flow, verification and privacy settings. The mockup’s example devices and transfers are never inserted into production history. The optional `ShareAppearanceTest` captures Home, Transfers, Devices, Sharing settings, Clipboard and Send files. Its synthetic receipts live only in memory. All six S26 screenshots were captured and visually checked.
