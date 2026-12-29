# PcPrint ("Printers & scanners")

Printing and scanning for LineageOS for PCs (`lineage_pc_x86_64`): driverless first, with optional printer drivers for printers that need one. Kotlin + Jetpack Compose +
Material 3 (wallpaper colors), package `org.lineageos.pcprint`, a privileged platform-signed app in `system_ext`.

![Printers and scanners found on the network.](docs/screenshots/01-printers.png)
![Optional printer drivers, for printers that need one.](docs/screenshots/02-printer-drivers.png)

| Part | Where | What |
|---|---|---|
| `PcPrint` | `src/`, `res/`, `etc/` | the print service and the "Printers & scanners" app (`android_app`, `platform_apis`, `certificate: "platform"`, `privileged`) |
| `PcPrintCore` | `core/` | the protocols in plain Kotlin (no Android): IPP, PWG raster, Apple raster, eSCL, DNS-SD records |

It replaces AOSP's Default Print Service (`overrides: ["BuiltInPrintService"]`), which finds the same printers:
with both, each printer would show twice in the print dialog.

## What it does

### Printing, in every app

`PcPrintService` is an Android `PrintService`: it shows up in Settings > Printing and in the print dialog of every
app (Chrome, Files, the PDF viewer, Office apps...).

- **Finds printers** on the network by DNS-SD over mDNS (`_ipp._tcp`, `_ipps._tcp`, through `NsdManager` and its
  service info callbacks, which give the addresses and the TXT record and say when a printer goes away), on USB
  (IPP over USB, see below), and printers added by address in the app.
- **Asks the printer** what it can do (Get-Printer-Attributes with `all` and `media-col-database`) and gives the
  print dialog its paper sizes (PWG self-describing names to Android sizes, unknown sizes by their measures), the
  smallest margins (`media-*-margin-supported`), resolutions, color or black and white, two-sided (long and short
  edge), copies and orientation (pages come in the orientation chosen in the dialog; printers turn PDF pages to
  fit the paper, and the rasterizer turns raster pages itself). Quality (draft, normal, high) is in the
  dialog's "More options" (`AdvancedOptionsActivity`), since Android's dialog has no field for it.
- **Sends the job** as PDF when the printer takes `application/pdf`. Otherwise it renders the PDF with
  `PdfRenderer` into PWG raster (`image/pwg-raster`, PWG 5102.4) or Apple raster (`image/urf`), at the resolution
  the quality asks for, in color (`srgb_8`, `SRGB24`) or gray (`sgray_8`, `W8`), page by page in 256-row bands
  (a 600 dpi page never needs the whole bitmap). Pages are fitted to the paper and turned when their orientation
  differs. Back sides of two-sided raster jobs are flipped or rotated as the printer asks
  (`pwg-raster-document-sheet-back`, URF `DM1` to `DM4`). Copies of a PDF are made by the printer
  (`copies`); copies of a raster job are in the stream itself, since many printers ignore `copies` for raster
  (with a blank back side between copies of an odd two-sided document).
- **Follows the job** (Get-Job-Attributes every 2 s) and shows it in Android's print notification: preparing,
  sending, printing, blocked with the printer's problem (out of paper, jam, door open, out of ink...), done,
  canceled or failed with a short reason. Cancel in the notification sends Cancel-Job.

### The app

The launcher entry "Printers & scanners" ("Impressoras e scanners"), a desktop window like Files: the printers and
scanners on the left with a status dot, the selected one on the right.

- **Printer**: name, model, location, state, problems as banners (errors in red, warnings in amber), ink and toner
  levels (`marker-names`, `marker-colors` as color swatches, `marker-levels`, `marker-low-levels`), the current
  queue (Get-Jobs `not-completed`, each job can be canceled), and what it can do (connection and address, color,
  two-sided, paper sizes, document formats, resolutions, copies). **Print test page** draws a one-page PDF
  (frame at the printable edge, color bars, gray steps, fine lines, text sizes, printer, paper and date) and sends
  it the same way the print service does. **Printer web page** opens `printer-more-info` or the record's
  `adminurl`. The state refreshes every 5 s while shown.
- **Add printer** (also Settings > Printing > Add printer): an address such as `192.168.0.20`, `printer.local:631`,
  `ipp://host/ipp/print`, `ipps://host:443/ipp/print` or `[fe80::1]`. Without a path the app tries `/ipp/print`,
  `/ipp/printer`, `/ipp` and `/`; without `ipp://` or `ipps://` it tries plain IPP and then IPP over TLS. The printer must answer Get-Printer-Attributes before it is added. Added printers
  can be removed.
- **Scanner** (eSCL, also called AirScan): found by DNS-SD (`_uscan._tcp`, `_uscans._tcp`) and on IPP-over-USB
  printers whose eSCL server answers. Settings: source (glass, document feeder, both sides), color, gray or black
  and white, resolution (the scanner's list), area (whole glass, A4, Letter, A5, 10 x 15 cm, or an area marked by
  dragging on the preview), how to save (one PDF, or one JPEG or PNG per page) and where (**Save in**: the Scans
  folders, or Downloads; the last choice is remembered). **Preview** scans the whole
  glass at 75 dpi. **Scan** adds pages (all the feeder holds, one from the glass); pages can be opened large,
  reordered, rotated and deleted (buttons on hover, right-click menu, keyboard). **Save** writes to
  `Documents/Scans` (PDF) or `Pictures/Scans` (images), or to `Download`, through MediaStore for the user the app
  runs as, and offers to open the result; **Share** sends them to another app without keeping a copy.
- **Older network scanners** (WS-Scan, the "WSD" scanning Windows uses; **off by default**, More menu > "Find older
  network scanners"): many multifunction printers that predate AirScan only scan over WS-Scan. When it is on, the app
  sends a WS-Discovery probe (SOAP over UDP to `239.255.255.250:3702`, for `wsdp:Device` and `wscn:ScanDeviceType`)
  each time it looks for devices, reads the metadata of every device that answers (WS-Transfer Get) and lists the
  ones that host a `ScannerServiceType` service, with the same screen and settings as eSCL scanners
  (GetScannerElements for the capabilities, CreateScanJob, RetrieveImage with its MTOM/XOP image part, CancelJob).
  A scanner that also speaks eSCL (same UUID or address) is used over eSCL and listed once. Images come as JPEG
  (`jfif`/`exif`), PNG, BMP (`dib`) or PDF, whichever the scanner offers.
- **Certificates**: printers sign their own TLS certificates, so a CA check would refuse every one. The app pins
  the certificate a printer shows the first time (SHA-256, per host and port) and refuses a different one later
  until the person chooses **Trust** in the banner.

### Printer drivers (optional)

Printers that only work with a driver (older USB printers, PCL or PostScript only, GDI printers) get one from
CUPS and the drivers Debian packages, installed on request in a Linux container of PcTerminal's `pc-containerd`.
The page "Printer drivers" ("Drivers de impressora", at the bottom of the sidebar and in the ⋮ menu):

- **Install drivers** downloads Debian (stable) from images.linuxcontainers.org, checks its SHA-256, has
  `pc-containerd` create the container `printers`, starts it and installs `cups`, `cups-client`, `cups-filters`,
  `ghostscript` and `printer-driver-all` (Gutenprint, foo2zjs, splix, HPCUPS and the rest), then `hplip`,
  `foomatic-db-compressed-ppds`, `openprinting-ppds`, `printer-driver-cups-pdf` and `poppler-utils` when the
  release has them. Progress comes from apt's status lines. About 1 GB.
- CUPS listens on the loopback only, on port 8631 (`Listen 127.0.0.1:8631`, no `Browsing`), so nothing on the
  network sees it. Containers share the host network, so its queues are ordinary IPP printers for the print
  service: they show up in every app's print dialog with their names, and the app's printer pages work for them
  (state, queue, test page). The container has no init system: the app starts `cupsd` when the port does not
  answer (at every start of the app or the print service).
- **Add a printer with a driver**: choose a USB printer that needs a driver (USB printer class without IPP over
  USB; its IEEE 1284 device id is read with GET_DEVICE_ID), a raw (`_pdl-datastream._tcp`, port 9100), LPD
  (`_printer._tcp`) or IPP printer found on the network, or type an address (raw printing on port 9100 unless
  another port is given); then the driver (`lpinfo -m`, searchable, with `lpinfo --device-id` suggestions first);
  then the name. The app runs `lpadmin -p ... -E -v ... -m ...`, `cupsenable` and `cupsaccept`.
- **USB printers stay with Android.** The container never sees the USB device: for each USB printer with a queue
  the app listens on a loopback port (9101 and up) and copies what CUPS sends there (`socket://127.0.0.1:<port>`)
  to the printer's bulk OUT endpoint, and the printer's answers back. Handing `/dev/bus/usb` to the container
  would not work: its uids are not root on the host, and Android's USB service would fight CUPS' usb backend over
  the device. The bridge runs in the app's process, which is alive while a job is sent and followed.
- **Open the CUPS page** (advanced) opens CUPS' own web page at `http://127.0.0.1:8631/`.
- **Remove drivers** deletes the container with its queues. The space it takes is shown.

The app runs as `android.uid.system`, which `pc-containerd` trusts; commands run as the container's root on a pty
(`exec` with `pty`), each ending with a mark of its exit status, since the protocol reports none.

### Printer sharing (optional, off by default)

A printer this computer reaches (USB, a queue of the printer drivers, or a printer added by address, for
example one on another network only the PC reaches) can be shared with the phones, tablets and computers on
the same network. The printer's page has a **Sharing** card with **Share this printer**, off until the person
turns it on. A shared printer is an IPP Everywhere / AirPrint printer on this computer:

- **Found like any network printer**: `NsdManager` announces `_ipp._tcp` (and `_ipps._tcp` when TLS could be
  set up) with the `_universal` subtype iPhones look for and `_print`, and the Bonjour Printing / AirPrint TXT
  keys: `rp`, `ty`, `product`, `note`, `adminurl`, `pdl`, `URF`, `UUID`, `Color`, `Duplex`, `Copies`,
  `PaperMax`, `TLS`, `air=none`. The name is "Printer @ Computer". iPhones and iPads (AirPrint), Android's
  default print service and Mopria, macOS, Windows and Linux (CUPS, driverless) print to it without a driver.
- **IPP server in the app** (`core/share/`): Print-Job, Validate-Job, Create-Job + Send-Document, Cancel-Job,
  Get-Job-Attributes, Get-Jobs and Get-Printer-Attributes, HTTP/1.1 with keep-alive, `100 Continue` and chunked
  bodies, gzip documents. Port 8632 (plain) and 8633 (TLS), or any free port when those are taken (631 needs
  root). The printer attributes are the printer's own (paper sizes with margins, color, two-sided, quality,
  supplies, state) with the server's URIs, name, UUID, formats, operations and queue in their place;
  attributes that point at the printer's own web server are left out.
- **Formats**: PDF, PWG raster (`image/pwg-raster`) and Apple raster (`image/urf`), or
  `application/octet-stream` (the format is read from the first bytes). PDF is printed the way the app prints
  its own: as is when the printer takes PDF, rendered into its raster otherwise (`JobSender`). A raster the
  printer takes goes as is; PWG and Apple raster are rewritten into each other row by row
  (`RasterTranscoder`, 8-bit gray and sRGB), so a printer that only knows one still gets jobs from iPhones and
  from Android. Copies the printer cannot make of a raster are sent again. `finishings`, `output-bin`,
  `print-content-optimize` and `print-rendering-intent` go on to the printer when it supports them.
- **Through the existing paths**: jobs go out through the printer's own connection (`Connections`: network,
  IPP over USB, the drivers' CUPS on the loopback), one after the other per printer, and each job's state
  follows the printer's job (Get-Job-Attributes), so phones see printing, stopped (out of paper...), done.
- **Who may print**: only devices on this computer's own networks (the address must be in the subnet of one
  of its interfaces, or link-local) reach the server; other connections are closed at once. With **Ask before
  a new device prints** (on by default once sharing is on), the first job of a device the person never
  answered for waits (pending-held) while a notification asks **Allow** or **Block**; the answer is
  remembered per address and listed in the card, where it can be forgotten. No answer in 10 minutes cancels
  the waiting jobs.
- **Running**: a foreground service (`specialUse`) with a quiet notification keeps the app alive while a
  printer is shared, also after a restart (`BOOT_COMPLETED`). While sharing, the app keeps looking for USB
  printers and the drivers' queues, so the shared printer is there without opening the window. A USB printer
  that is unplugged stops being announced and comes back when plugged in. The computer's own shared printers
  are not listed again among the network printers.
- **TLS**: an EC key in the Android keystore with a self-signed certificate, made once; the key never leaves
  the keystore. Without it, only plain IPP is announced.
- `http://<computer>:8632/` is a small page with the shared printers and their state (the records' `adminurl`).

### Keyboard and mouse

| Keys | What |
|---|---|
| F5, Ctrl+R | Refresh: look again on the network and USB, read the shown device again |
| Ctrl+N | Add printer |
| Ctrl+P | Print test page |
| Shift+Delete | Remove the added printer |
| Ctrl+Shift+Enter | Preview |
| Ctrl+Enter | Scan (one more page) |
| Ctrl+S, Ctrl+Shift+S | Save, Share |
| Delete, Ctrl+Left, Ctrl+Right, Ctrl+Shift+R | Delete, move back, move forward, rotate the selected page |
| Alt+Up, Alt+Down | Previous, next printer or scanner |
| F1 | Keyboard shortcuts |

Right-click works on printers, scanners, pages and queued jobs.

## How it works

```
core/  http/   HttpWire (HTTP/1.1: Content-Length, chunked, EOF), SocketTransport (TCP, TLS + PinnedTrustManager)
       ipp/    Ipp (RFC 8010 encoding, collections), IppClient (Get-Printer-Attributes, Print-Job, Get-Job-Attributes,
               Get-Jobs, Cancel-Job), PrinterDescription, Media (PWG names), StateReasons, JobPlanner (format,
               ticket, raster plan, page sequence, back side transforms)
       raster/ Raster (row compression shared by PWG raster and Apple raster, both writers, pixel rows)
       escl/   Escl (ScanClient, the interface the scan screen uses; ScannerCapabilities, ScannerStatus, ScanSettings,
               ScanJobs and NextDocument)
       wsd/    Soap (SOAP 1.2 envelopes, faults), WsDiscovery (probe, ProbeMatches, metadata, scanner entries),
               WsScan (WsdScanClient, capabilities, scan ticket, MTOM parts)
       Devices (endpoints, DNS-SD records grouped by UUID, typed addresses), Scanning (choices, regions, pages)
       raster/RasterReader (PWG and Apple raster readers, RasterTranscoder), http/HttpServer (server side of HTTP/1.1)
       share/  IppShareServer (the IPP operations), ShareHttpServer (sockets, keep-alive, web page),
               SharedAttributes, ShareFormats (what reaches the printer how), ShareRecords (DNS-SD TXT),
               ShareJobs (queue), ClientTicket, LocalNetworks
src/   net/NetworkDiscovery (NsdManager), net/WsdDiscovery (WS-Discovery over UDP), usb/UsbPrinters (IPP over USB), Connections, PrinterStatus,
       print/ (PcPrintService, Capabilities, JobSender, AdvancedOptionsActivity), render/ (PdfRasterizer, TestPage),
       scan/ (ScanJobs, ScanOutput), ShareProvider, MainViewModel, ui/ (Compose),
       share/ (PrinterSharing, ShareForwarder, ShareAccess, ShareAdvertiser, ServerTls, SharingService)
```

**IPP over USB**: a printer exposes interfaces of class 7 (printer), subclass 1, protocol 4; each carries one HTTP
connection on its bulk endpoints, and the printer's IPP server and eSCL server answer there at `localhost`. The app
claims every such interface (detaching `usblp`, which only binds protocols 1 to 3 anyway), selects the alternate
setting, and keeps one keep-alive HTTP channel per interface; requests wait for a free channel, so printing and
status reads can run side by side. It grants itself the device (`UsbManager.grantPermission`, `MANAGE_USB`), so no
dialog asks. USB printers are listed when plugged in and leave when unplugged.

**Endpoints**: a printer that announces `_ipps` and `_ipp` is reached over TLS first; when that address does not
answer the other one is tried, and the one that worked is used first next time. A changed certificate is never
skipped silently.

**Local network**: Android 17 blocks LAN addresses to apps without `ACCESS_LOCAL_NETWORK`; PcPrint holds it from
the first start (`etc/default-permissions-pcprint.xml`).

## Checking on the host

No Android build is needed for these (the project does not add new tests):

```
tools/typecheck.sh                                         # core alone, then core + UI against out/ jars
python3 -m unittest discover -s tools -p check_strings.py  # texts: both languages, placeholders, no em dash
```

Keep the machine free: `systemd-run --user --scope -p MemoryMax=2G tools/typecheck.sh` (the compiler runs with
`-Xmx1536m`).

In the VM: open Printers & scanners, add a printer by address, print a test page, scan; print from any app and
watch the print notification. An IPP Everywhere printer can be simulated on another machine with CUPS'
`ippeveprinter` (and a scanner with `airscan` test tools or any eSCL scanner on the LAN). Printer sharing: turn
on **Share this printer**, then print from a phone on the same Wi-Fi (iPhone print dialog, Android's default print
service), or check from another computer with `ippfind` and `ipptool -tv ipp://<computer>:8632/ipp/print/<id>
ipp-everywhere.test`.

## Build integration

- `device.mk`: `PRODUCT_PACKAGES += PcPrint` (it pulls `privapp-permissions-pcprint.xml` and
  `default-permissions-pcprint.xml`, and replaces `BuiltInPrintService`).
- `local_manifest.xml`: `<project path="packages/apps/PcPrint" name="android_packages_apps_PcPrint" remote="pc"
  revision="lineage-24.0" />`.
- The app is `android.uid.system` (`system_app`), for `pc-containerd`. No new SELinux rules: `system_app` already
  connects to `pc-containerd` (PcTerminal's policy) and may use the network and USB host devices.
- Printer drivers need PcTerminal's `pc-containerd` in the build (it is, in `device.mk`). Without it the drivers
  page says so and everything else works.
- Printer sharing: `system_app` may already bind TCP ports and use the keystore; the foreground service, the
  boot receiver and `START_FOREGROUND_SERVICES_FROM_BACKGROUND` (privapp allowlist) are in this repository,
  and `POST_NOTIFICATIONS` is granted by default (`default-permissions-pcprint.xml`).

## Limits

- Without the optional drivers, only driverless printers (IPP Everywhere, AirPrint, Mopria, IPP over USB).
- Printers that ask for a login (IPP authentication) are refused with a message; the app has no login prompt.
- Printer sharing: one document per job, no IPP authentication, no Identify-Printer; page ranges and several
  pages a sheet are done by the device that prints. Sharing runs while the person is logged in (the app runs
  as their user).
- Scanners: eSCL, and WS-Scan when turned on. Scanners that only offer PDF are split into PNG pages so each
  page can be moved and rotated. WS-Scan: devices that answer the probe without `XAddrs` (they expect a Resolve)
  and IPv6-only devices are not listed yet; the scanner's own scan button (WS-Scan's scan-to-PC events) is not used.
- USB scanners that are not IPP-over-USB printers (most flatbed scanners) need SANE, which is not here yet. The plan:
  `sane-backends` and `sane-airscan` from Debian in the same `printers` container the drivers use, the scanner
  given to the container with pc-containerd's `usb_share` (libusb needs the device node; the IPP-USB bridge trick
  the printers use does not fit SANE's USB backends), `scanimage -L`, `scanimage -A` and `scanimage --format=png`
  run through the container's pty like the driver scripts, and their options mapped onto the same screen as a
  third scan protocol (`ScanProtocol.SANE`). Proprietary backends (Epson's `epkowa`, Brother's `brscan`) stay out.

## License

Apache License 2.0, see [LICENSE](LICENSE). Copyright 2026 Mateus Seiboth. Third-party code keeps its own
license (see Credits).

## Credits

This app is part of LineageOS for PCs and builds on:

- [LineageOS](https://lineageos.org) ([GitHub](https://github.com/LineageOS)): the platform and build tree.
- [The Android Open Source Project](https://source.android.com): the print framework, `NsdManager`, the USB host
  API, `PdfRenderer` and `PdfDocument`, the Kotlin compiler and the Jetpack Compose, AndroidX and Material icons
  prebuilts it is built with. AOSP's BuiltInPrintService was read as a reference for how a print service talks to
  the print spooler; no code was taken from it.
- [CUPS](https://openprinting.github.io/cups/), [OpenPrinting](https://openprinting.github.io) and the
  [Debian](https://www.debian.org) printer driver packages, installed unchanged in the optional container; nothing
  of them is in this repository.
- The specifications it implements: IETF [RFC 8010](https://www.rfc-editor.org/rfc/rfc8010) and
  [RFC 8011](https://www.rfc-editor.org/rfc/rfc8011) (IPP/1.1), the [PWG](https://www.pwg.org) IPP Everywhere,
  PWG raster (5102.4) and media names (5101.1) standards, the USB-IF IPP over USB specification, and the
  [Mopria](https://mopria.org) eSCL specification. The [CUPS](https://openprinting.github.io/cups/) documentation
  was the reference for the Apple raster page header; no code was taken from it.

Thanks to everyone behind these projects.
