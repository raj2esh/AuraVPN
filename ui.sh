#!/bin/bash
# Tiny adb UI driver. Usage: ui.sh tap "Text" | text "string" | back | dump | has "Text"
ADB=~/Android/platform-tools/adb
dump() { $ADB shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; $ADB exec-out cat /sdcard/ui.xml; }
case "$1" in
  tap) dump | python3 -c '
import sys,re
x=sys.stdin.read(); t=sys.argv[1]
for m in re.finditer(r"<node[^>]*?(?:text|content-desc)=\"([^\"]*)\"[^>]*?bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"",x):
    if m[1]==t or (len(sys.argv)>2 and t in m[1]):
        print((int(m[2])+int(m[4]))//2,(int(m[3])+int(m[5]))//2); break
else: print("NOTFOUND")' "$2" "${3:-}" | { read a b; if [ "$a" = NOTFOUND ]; then echo "not found: $2"; exit 1; else $ADB shell input tap $a $b; fi; } ;;
  text) $ADB shell input text "$2" ;;
  back) $ADB shell input keyevent 4 ;;
  has) dump | grep -c "$2" ;;
  texts) dump | grep -oE "text=\"[^\"]+\"" | head -${2:-40} ;;
esac
