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
    signal clipboardHistoryReceived(string search, var rows, var devices)
    function send(req) {lastRequest=req}
}''')
    (tmp/'tst_file_limit.qml').write_text('''import QtQuick
import QtTest
TestCase {
    name:"FilesPerTransfer";visible:true;width:430;height:720;when:windowShown
    LivePhoneBridge{id:service}
    PhoneSharing{id:panel;anchors.fill:parent;live:service}
    function test_clipboardHistory() {
        panel.selectSection("Clipboard")
        tryVerify(()=>service.lastRequest?.op==="clipboard.history")
        const search=findChild(panel,"sharing-clipboard-search")
        search.text="fixture";tryVerify(()=>service.lastRequest?.payload.search==="fixture")
        service.clipboardHistoryReceived("other",[{id:"old",title:"old"}],[])
        compare(panel.clipRows.length,0)
        service.clipboardHistoryReceived("fixture",[{id:"row",title:"<b>literal</b>",format:"Formatted text",pinned:false,expires:0}],[])
        compare(panel.clipRows.length,1)
        findChild(panel,"clipboard-pin-row").clicked()
        compare(service.lastRequest.op,"clipboard.edit");compare(service.lastRequest.payload.pinned,true)
        findChild(panel,"clipboard-copy-row").clicked()
        compare(service.lastRequest.op,"clipboard.copy");compare(service.lastRequest.payload.id,"row")
        findChild(panel,"clipboard-delete-row").clicked()
        compare(service.lastRequest.op,"clipboard.edit");verify(service.lastRequest.payload.remove)
        panel.selectSection("Files");compare(panel.clipRows.length,0)
    }
    function test_enginesAndDrop() {
        const classic=findChild(panel,"file-engine-classic"), enhanced=findChild(panel,"file-engine-enhanced")
        verify(classic.active);verify(!enhanced.active)
        enhanced.clicked();compare(service.lastRequest.op,"files.engine.set");compare(service.lastRequest.payload.engine,"enhanced")
        service.shareState={phase:"Idle",engine:"enhanced",phones:[{id:"peer",name:"Test phone"}]}
        verify(enhanced.active);verify(panel.fileReady);compare(panel.receiver.id,"peer")
        let accepted=false
        const event={hasUrls:true,urls:["file:///tmp/one%20file","file:///tmp/two"],acceptProposedAction:()=>{accepted=true}}
        panel.deliverDrop(event);verify(accepted);compare(service.lastRequest.op,"files.send")
        compare(service.lastRequest.payload.phone,"peer");compare(service.lastRequest.payload.urls,event.urls)
        accepted=false;event.urls=["https://example.invalid/"];panel.deliverDrop(event);verify(!accepted)
        service.shareState={phase:"Receiving",engine:"enhanced",phones:[{id:"peer",name:"Test phone"}]}
        event.urls=["file:///tmp/two"];panel.deliverDrop(event);verify(!accepted);verify(!classic.enabled)
        service.shareState={phase:"Idle",maxFiles:256,maxFileLimit:2048}
    }
    function test_folderInBothEngines() {
        for (const engine of ["classic","enhanced"]) {
            service.shareState={phase:"Idle",engine:engine,folder:{canConnect:true}}
            const connect=findChild(panel,"android-folder-connect")
            verify(connect.visible && connect.enabled);connect.clicked();compare(service.lastRequest.op,"files.mount.connect")
            service.shareState={phase:"Idle",engine:engine,folder:{available:true,name:"Fixture",cacheMiB:64}}
            const start=findChild(panel,"android-folder-mount"), cache=findChild(panel,"android-folder-cache")
            verify(start.visible && start.enabled);start.clicked();compare(service.lastRequest.op,"files.mount.start")
            compare(cache.currentIndex,2);cache.activated(0);compare(service.lastRequest.payload.mib,0)
            service.shareState={phase:"Idle",engine:engine,folder:{mounted:true,online:true,path:"/test",browsers:["dolphin"]}}
            const open=findChild(panel,"android-folder-open");verify(open.visible && open.enabled)
            open.clicked();compare(service.lastRequest.op,"files.mount.open")
        }
        service.shareState={phase:"Idle",maxFiles:256,maxFileLimit:2048}
    }
    function test_scheduledFiles() {
        service.shareState={phase:"Idle",queueDevices:[{id:"paired",label:"Galaxy"}],queue:[]}
        panel.selectSection("Queue")
        const pick=findChild(panel,"queue-pick")
        verify(pick.visible && pick.enabled)
        pick.clicked();compare(service.lastRequest.op,"files.queue.pick")
        compare(service.lastRequest.payload.phone,"paired");compare(service.lastRequest.payload.priority,"normal")
        verify(panel.queueDate("2026-02-30 23:34")===0)
        verify(panel.queueDate("2027-02-28 23:34")>0)
        panel.selectSection("Files")
    }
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
