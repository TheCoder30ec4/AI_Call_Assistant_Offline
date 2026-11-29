#!/bin/bash
# Copies the AI models to the phone. Usage: push_models.sh <folder from get_models.sh>
#
# They're left in /data/local/tmp (readable only by adb's shell user). When the app next connects to
# Shizuku it imports them into its private storage and deletes this copy. Needs ~6 GB free while
# both copies exist.
set -eu
ADB="${ADB:-adb}"
PACKAGE=app.offlinevoice.callprobe
DEST=/data/local/tmp/ai-call-assistant/models

"$ADB" shell pm path "$PACKAGE" >/dev/null || { echo "Install the app first."; exit 1; }
STAGING="$DEST.staging"

# Push into a staging folder the app doesn't look at, so it can never import a half-written file.
"$ADB" shell "rm -rf $STAGING && mkdir -p $STAGING"
"$ADB" push "$1/." "$STAGING/"
# Then move everything into place (each rename is instant). Folders that already exist get the
# staged files moved into them.
"$ADB" shell "mkdir -p $DEST && cd $STAGING && for e in *; do [ -e \"\$e\" ] || continue; if [ -d \"\$e\" ] && [ -d $DEST/\$e ]; then mv -f \$e/* $DEST/\$e/; else mv -f \$e $DEST/; fi; done; cd / && rm -rf $STAGING"
"$ADB" shell du -sh "$DEST"
echo "Now open AI Call Assistant (with Shizuku running). It imports the models in a minute or two."
