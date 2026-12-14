package nocom.rian.clipboardmanager;

import android.content.ClipData;

interface IClipboardUserService {
    void destroy() = 16777114;
    void exit() = 1;
    ClipData getPrimaryClip(int userId) = 2;
}
