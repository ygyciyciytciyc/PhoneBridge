"""Exercise the installed panel's numeric control offline with the production QML and a fake service."""
import os
from pathlib import Path
import shutil
import subprocess as sp
import sys
import tempfile

root=Path(__file__).resolve().parents[3]; ui=root/'quickshell/CallApp'; source=root/'phonebridge/backend/widget/PhoneSharing.qml'
assert source.read_bytes()==(ui/'PhoneSharing.qml').read_bytes(), 'Packaged and source panels differ'
with tempfile.TemporaryDirectory() as work:
    tmp=Path(work);theme=tmp/'qs/StatusbarApp/BarTheme';theme.mkdir(parents=True)
    shutil.copy2(root/'quickshell/StatusbarApp/BarTheme/Theme.qml',theme)
    (theme/'qmldir').write_text('module qs.StatusbarApp.BarTheme\nsingleton Theme 1.0 Theme.qml\n')
    shutil.copy2(source,tmp)
    for component in ('CallIcon','CallButton','PhoneText','PhoneField'):
        shutil.copy2(ui/(component+'.qml'),tmp)
    (tmp/'LivePhoneBridge.qml').write_text('''import QtQuick
QtObject {
    property var shareState: ({phase:"Idle",maxFiles:256,maxFileLimit:2048})
    property var shareDiscovery: ({}); property var clipboardState: ({})
    property var calls: []; property var desktop: ({}); property var status: ({})
    property bool connected:false; property string sharingNotice:"";property var lastRequest
    function send(req) {lastRequest=req}
}''')
    (tmp/'tst_file_limit.qml').write_text('''import QtQuick
import QtTest
TestCase {
    name:"FilesPerTransfer";width:430;height:720;when:windowShown
    LivePhoneBridge{id:service}
    PhoneSharing{id:panel;anchors.fill:parent;live:service}
    function test_localLimit() {
        const field=findChild(panel,"sharing-file-limit"), button=findChild(panel,"sharing-save-limit")
        verify(field!==null && button!==null);verify(!button.enabled)
        for(const n of ["","0","256","2049","abc"]) {field.text=n;verify(!button.enabled,n)}
        for(const n of ["1","100","1001","2048"]) {field.text=n;verify(button.enabled,n);button.clicked();compare(service.lastRequest.op,"files.limit.set");compare(service.lastRequest.payload.maxFiles,Number(n))}
        service.shareState={phase:"Idle",maxFiles:2048,maxFileLimit:2048};verify(!button.enabled)
    }
}''')
    env=dict(os.environ,QT_QPA_PLATFORM='offscreen',QT_QUICK_BACKEND='software',XDG_CACHE_HOME=str(tmp/'cache'))
    runner=sys.argv[1] if len(sys.argv)>1 else str(Path(sp.check_output(['qmake6','-query','QT_INSTALL_BINS'],text=True).strip())/'qmltestrunner')
    sp.run([runner,'-input',str(tmp),'-import',str(tmp),'-o','-,txt'],env=env,check=True,timeout=20)
