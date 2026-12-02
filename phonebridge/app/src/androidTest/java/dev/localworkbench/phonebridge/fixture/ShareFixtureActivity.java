package dev.localworkbench.phonebridge.fixture;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;

/** Runs outside instrumentation, on the same footing as an ordinary app using Android Sharesheet. */
public class ShareFixtureActivity extends Activity {
    private Uri make(String label,int size) throws IOException {
        File file=new File(getCacheDir(),"PB-fixture-"+label+".bin");
        byte[] bytes=new byte[size];
        for(int i=0;i<size;i++)bytes[i]=(byte)(i*31+17);
        Files.write(file.toPath(),bytes);
        return new Uri.Builder().scheme("content").authority(ShareFixtureProvider.AUTHORITY).appendPath(file.getName()).build();
    }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        String label=getIntent().getStringExtra("label");
        if(label==null || !label.matches("[A-Za-z0-9-]{1,28}")){finish();return;}
        try {
            ArrayList<Uri> uris=new ArrayList<>();
            int size = getIntent().getBooleanExtra("measureSpeed", false) ? 32 * 1024 * 1024 + 53 : 443213;
            uris.add(make(label,size));
            if(getIntent().getBooleanExtra("multiple",false))uris.add(make(label+"-empty",0));
            Intent send=new Intent(uris.size()>1?Intent.ACTION_SEND_MULTIPLE:Intent.ACTION_SEND);
            send.setType("application/octet-stream");
            if(uris.size()>1)send.putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris);
            else send.putExtra(Intent.EXTRA_STREAM,uris.get(0));
            ClipData clip=ClipData.newRawUri("Synthetic test fixture",uris.get(0));
            for(int i=1;i<uris.size();i++)clip.addItem(new ClipData.Item(uris.get(i)));
            send.setClipData(clip);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if(getIntent().getBooleanExtra("chooser",false)) {
                startActivityForResult(Intent.createChooser(send,null),1);
                return;
            }
            String target = getIntent().getBooleanExtra("shareApp", false) ? "dev.localworkbench.phonebridge.share" : "dev.localworkbench.phonebridge";
            startActivity(send.setPackage(target));
        } catch(IOException e){throw new IllegalStateException(e);}
        finish();
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request==1)finish();
    }
}
