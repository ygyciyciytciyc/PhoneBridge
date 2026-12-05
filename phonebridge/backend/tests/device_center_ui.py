"""Exercise the shipped dashboard and SIM chooser with a changing live roster."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[3]
ui = root/"quickshell/CallApp"
with tempfile.TemporaryDirectory(prefix="phonebridge-center-ui-") as folder:
    work=Path(folder)
    theme=work/"qs/StatusbarApp/BarTheme"
    theme.mkdir(parents=True)
    shutil.copy2(root/"quickshell/StatusbarApp/BarTheme/Theme.qml",theme)
    (theme/"qmldir").write_text("module qs.StatusbarApp.BarTheme\nsingleton Theme 1.0 Theme.qml\n")
    for c in ("CallIcon","CallButton","PhoneText","DialRoutePicker","DeviceCenter"):
        shutil.copy2(ui/(c+".qml"),work)
    (work/"LivePhoneBridge.qml").write_text("""import QtQuick
QtObject {
    property var devices: []
    property var request: ({})
    function manage(op,id,changes){request={op:op,id:id,changes:changes}}
}""")
    (work/"tst_devices.qml").write_text("""import QtQuick
import QtQuick.Controls
import QtTest
TestCase {
    id:t;name:"MultiPhoneControlCenter";width:630;height:430;visible:true;when:windowShown
    property var alpha: ({id:"a",label:"Galaxy S26 Ultra",connected:true,selected:true,battery:38,charging:false,sim:[{id:1,slot:0}],policy:{audio:true,notifications:true}})
    property var beta: ({id:"b",label:"Galaxy S24 FE",connected:true,selected:false,battery:84,charging:true,sim:[{id:4,slot:0,carrier:"Work"},{id:6,slot:1,carrier:"Personal"}],policy:{audio:false,notifications:true}})
    property var result: null
    Rectangle {anchors.fill:parent;color:"#232131"}
    LivePhoneBridge {id:backend;devices:[t.alpha,t.beta]}
    DeviceCenter {id:center;anchors.fill:parent;anchors.margins:12;live:backend}
    DialRoutePicker {id:picker;live:backend;onConfirmed:(mode,party)=>{t.result=party}}
    function test_dashboardAndRouting() {
        tryVerify(()=>findChild(center,"focus-b")!==null)
        findChild(center,"focus-b").clicked()
        compare(backend.request.op,"device.select");compare(backend.request.id,"b")
        const sound=findChild(center,"audio-b")
        compare(sound.checked,false)
        sound.toggle();sound.clicked()
        compare(backend.request.changes.audio,true);compare(backend.request.id,"b")
        picker.choose("voice",{number:"+12025550124"});tryCompare(picker,"opened",true)
        findChild(picker.contentItem,"outgoing-phone").activated(1)
        findChild(picker.contentItem,"outgoing-sim").activated(2)
        compare(picker.simId,"6")
        backend.devices=[t.alpha];tryCompare(findChild(picker.contentItem,"confirm-dial"),"enabled",false)
        backend.devices=[t.alpha,t.beta];tryCompare(findChild(picker.contentItem,"confirm-dial"),"enabled",true)
        findChild(picker.contentItem,"confirm-dial").clicked()
        compare(t.result.deviceId,"b");compare(t.result.simId,"6");compare(t.result.number,"+12025550124")
    }
}""")
    if len(sys.argv)>2:
        captures=Path(sys.argv[2]).resolve()
        captures.mkdir(parents=True, exist_ok=True)
        test=work/"tst_devices.qml"
        text=test.read_text()
        for point,file in (('const sound=', 'devices.png'), ('compare(picker.simId,"6")','dial-selection.png')):
            text=text.replace(point,'wait(120); grabImage(t).save('+json.dumps(str(captures/file))+'); '+point)
        test.write_text(text)
    env=dict(os.environ,QT_QPA_PLATFORM="offscreen",QT_QUICK_BACKEND="software",
             XDG_CONFIG_HOME=str(work/"config"),XDG_CACHE_HOME=str(work/"cache"))
    subprocess.run([sys.argv[1],"-input",str(work),"-import",str(work),"-o","-,txt"],env=env,check=True,timeout=22)
