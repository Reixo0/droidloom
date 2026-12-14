# Android's board lookup scans vendor/*/<device> with a bounded depth. Keep the
# authoritative product boundary grouped under android/device and expose it
# here when this repository is projected at vendor/larksdroid.
include vendor/larksdroid/android/device/larksdroid_arm64/BoardConfig.mk
