package dev.localworkbench.phonebridge.share;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.widget.TextView;
import java.io.File;
import java.nio.file.Files;
import java.util.UUID;

/** A separate test UID which copies generated data through Android's public clipboard. */
public class ClipboardSourceFixture extends Activity {
    private boolean copied;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView label = new TextView(this);
        label.setText("PhoneBridge clipboard test");
        setContentView(label);
    }
    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (!focus || copied) return;
        copied = true;
        String token = getIntent().getStringExtra("token");
        if (token == null || !UUID.fromString(token).toString().equals(token)) { finish(); return; }
        String label = "PB-" + token;
        ClipData data;
        if ("file".equals(getIntent().getStringExtra("format"))) {
            try {
                File dir = new File(getCacheDir(), "filesystem-fixtures/" + token);
                Files.createDirectories(dir.toPath());
                File file = new File(dir, label + ".bin");
                byte[] bytes = new byte[660000];
                for (int i=0; i<bytes.length; ++i) bytes[i]=(byte)(i%251);
                Files.write(file.toPath(), bytes);
                var uri = DocumentsContract.buildDocumentUri(getPackageName()+".folders","root/"+token+"/"+file.getName());
                data = new ClipData(label,new String[]{ClipDescription.MIMETYPE_TEXT_URILIST},new ClipData.Item(uri));
            } catch (java.io.IOException e) { throw new IllegalStateException(e); }
        } else if ("sensitive".equals(getIntent().getStringExtra("format"))) {
            data=ClipData.newPlainText(label,label+" sensitive");
            var extras=new android.os.PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE,true);
            data.getDescription().setExtras(extras);
        } else {
            String text = label + " from keyboard";
            data = ClipData.newHtmlText(label,text,"<b>"+text+"</b>");
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(data);
    }
    @Override public void onDestroy() {
        String token = getIntent().getStringExtra("token");
        if (token != null && token.matches("[0-9a-f-]{36}")) {
            File dir = new File(getCacheDir(), "filesystem-fixtures/" + token);
            new File(dir, "PB-"+token+".bin").delete();
            dir.delete();
        }
        super.onDestroy();
    }
}
