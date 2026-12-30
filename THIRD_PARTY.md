# Third-party components

The root MIT license applies to original UvcPilot code. External libraries retain their own licenses and notices. Source archives of this project exclude the dependency binaries.

| Component | Version or source | Use |
| --- | --- | --- |
| [UVCAndroid](https://github.com/shiyinghan/UVCAndroid) | [1.0.13](https://central.sonatype.com/artifact/com.herohan/UVCAndroid/1.0.13), Apache-2.0 for the Android layer | USB host, preview and recording |
| [UVCCamera](https://github.com/saki4510t/UVCCamera) | Upstream of UVCAndroid, copyright 2014–2017 saki | UVC and rendering code |
| [Hutool Core](https://github.com/dromara/hutool) | [5.8.35](https://central.sonatype.com/artifact/cn.hutool/hutool-core/5.8.35), MulanPSL-2.0 | UVCAndroid runtime utilities |

The UVCAndroid AAR supplies native libraries including libUVCCamera, [libusb](https://github.com/libusb/libusb), [libuvc](https://github.com/libuvc/libuvc), [libjpeg-turbo](https://github.com/libjpeg-turbo/libjpeg-turbo) and [libyuv](https://chromium.googlesource.com/libyuv/libyuv/). The relevant native code, build files and license notices are in the [UVCAndroid source tree](https://github.com/shiyinghan/UVCAndroid/tree/1.0.13/libuvccamera/src/main/jni). Check the precise upstream version, modifications, corresponding source and redistribution requirements, especially for LGPL components, before distributing a binary. The local development APK is for testing.


This software is based in part on the work of the Independent JPEG Group.

Source reference: [UVCAndroid 1.0.13](https://github.com/shiyinghan/UVCAndroid/tree/6018c7f20238832929cf61427427bb7828056260), including its native build system. No precompiled third-party libraries are stored in this source tree. See [license texts](licenses/).
