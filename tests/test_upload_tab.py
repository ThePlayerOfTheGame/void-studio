"""Exercise the phone layout with the actual region-to-touch transform."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

OVERLAY = Path(__file__).resolve().parents[1] / 'studio/src/main/java/player/studiodroid/overlay'


@unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'JDK required')
class UploadTests(unittest.TestCase):
    def test_preview_scroll_and_footer(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            (d / 'Rect.java').write_text('''package android.graphics;
public class Rect {
    public int left=85, top=196, right, bottom;
    public Rect(int w, int h) { right=left+w; bottom=top+h; }
    public int width(){return right-left;}
    public int height(){return bottom-top;}
    public int centerX(){return (left+right)/2;}
}''')
            (d / 'LorieView.java').write_text('''package com.termux.x11;
public class LorieView { public void setRegions(int[] data) {} }''')
            mapping = (OVERLAY / 'ColorTab.java').read_text().split('static float[] map(', 1)[1]
            (d / 'Check.java').write_text('''package player.studiodroid.overlay;
import android.graphics.Rect;
import com.termux.x11.LorieView;
class ColorTab { static float[] map(''' + mapping + '''
class Check {
    public static void main(String[] args) {
        for (int width : new int[]{924,1080})
        for (Rect room : new Rect[]{new Rect(1786,884), new Rect(1786,730), new Rect(1080,1670), new Rect(1440,2452)}) {
            int height = room.width()>room.height()?500:1138;
            int[] src = {134,419,width,height};
            int[] r = UploadTab.layout(src,room,17);
            assert r.length==32;
            for(int i=0;i<r.length;i+=8) {
                assert r[i+4]>=room.left && r[i+5]>=room.top;
                assert r[i+4]+r[i+6]<=room.right;
                assert r[i+5]+r[i+7]<=room.bottom-17;
                float[] p=UploadTab.map(r[i+4]+r[i+6]/2f,r[i+5]+r[i+7]/2f);
                assert Math.abs(p[0]-r[i]-r[i+2]/2f)<1;
                assert Math.abs(p[1]-r[i+1]-r[i+3]/2f)<1;
            }
            assert r[5]+r[7]<=r[21] : java.util.Arrays.toString(r);
            assert r[6]/(float)r[2]>room.width()/(float)width;
            int footer=r[29];
            boolean needsPan = r[1]+r[3] < r[25];
            assert UploadTab.pan(new LorieView(),r[4]+30,r[5]+30,-3000) == needsPan;
            assert r[1]+r[3]==r[25] && r[29]==footer;
            assert !UploadTab.pan(new LorieView(),r[4]+30,r[5]+30,-100);
            UploadTab.clear();
            assert !UploadTab.active();
        }
    }
}''')
            subprocess.run(['javac', '-d', tmp, OVERLAY / 'UploadTab.java', *d.glob('*.java')], check=True)
            subprocess.run(['java', '-ea', '-cp', tmp, 'player.studiodroid.overlay.Check'], check=True)


class DialogCardRegionTests(unittest.TestCase):
    def test_voice_button_hides_before_upload_tab_early_return(self):
        src = (OVERLAY / "MobileOverlay.java").read_text()
        self.assertIn('settingsOpen() && "Upload".equals(settingsKind)', src.split("private static void syncVoiceButton(", 1)[1].split("return;", 1)[0])
        self.assertLess(src.index("syncVoiceButton(activity);"), src.index("if (settingsFront() && pairTab(chromeTab)) return;"))

    def test_plain_card_sets_its_own_regions(self):
        # A Discard prompt over the Upload tab kept the Upload's regions: setRegions sat in the else of the
        # dialogSource branch, so only Upload/regioned dialogs ever set theirs.
        src = (OVERLAY / 'MobileOverlay.java').read_text()
        block = src.split('if (color) colorLayers = layers;', 1)[1].split('view.setRegionCornerRadius', 1)[0]
        self.assertTrue(block.lstrip().startswith('else view.setRegions(layers);'), block)
