#!/system/bin/sh
# Remove resources retired with Make it smaller; leave unrelated project files untouched.
set -eu
rm -f app/src/main/res/layout/dialog_shrink_size.xml app/src/main/res/drawable/ic_shrink.xml
