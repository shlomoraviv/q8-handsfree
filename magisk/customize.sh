#!/system/bin/sh
# Q8 Handsfree – Magisk / KernelSU / APatch module installer

ui_print " "
ui_print "  ==================================="
ui_print "     Q8 Handsfree  |  דיבורית Q8"
ui_print "  ==================================="
ui_print " "

API=$(getprop ro.build.version.sdk)
ui_print "- Android API: $API"
if [ "$API" -lt 33 ]; then
  ui_print "! Warning: designed for Android 13 (API 33)."
  ui_print "! Bluetooth profile properties may differ on this version."
fi

if [ ! -f "$MODPATH/system/priv-app/Q8Handsfree/Q8Handsfree.apk" ]; then
  abort "! APK missing from module – download the module again."
fi

ui_print "- Enabling Bluetooth hands-free (HFP-HF) role"
ui_print "- Enabling Bluetooth phonebook client (PBAP)"
ui_print "- Installing Q8 Handsfree as a privileged system app"

set_perm_recursive "$MODPATH" 0 0 0755 0644

ui_print " "
ui_print "- Done. REBOOT the player, then open 'דיבורית Q8'."
ui_print " "
