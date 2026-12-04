"""Exercise both shipped desktop forms with a private settings directory and a synthetic contact."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[3]
ui = root / "quickshell/CallApp"
with tempfile.TemporaryDirectory(prefix="phonebridge-forms-") as tmp:
    work = Path(tmp)
    theme = work / "qs/StatusbarApp/BarTheme"
    theme.mkdir(parents=True)
    shutil.copy2(root / "quickshell/StatusbarApp/BarTheme/Theme.qml", theme)
    (theme / "qmldir").write_text("module qs.StatusbarApp.BarTheme\nsingleton Theme 1.0 Theme.qml\n")
    for component in ("CallIcon","CallButton","PhoneText","PhoneField","PhoneContacts","PhoneBook","PhoneDialActions","ContactBadge","BridgeMessages"):
        shutil.copy2(ui/(component+".qml"),work)
    (work/"LivePhoneBridge.qml").write_text("""import QtQuick
QtObject {
    property bool connected:true
    property var capabilities: ({contactEditing:true,smsDrafts:true})
    property var notices:[]
    property var history:[]
    property var contacts:[{id:"7",lookup:"test",name:"Fixture",updatedAt:123,numbers:[{normalized:"+12025550194",raw:"+1 202 555 0194",dataId:"11"}]}]
    property var request:null
    signal contactEditFinished(bool ok,string reason)
    signal smsDraftFinished(bool ok,string reason)
    function send(value) {request=value}
}""")
    (work/"tst_forms.qml").write_text("""import QtQuick
import QtTest
TestCase {
    name:"ContactAndSmsForms";width:600;height:640;visible:true;when:windowShown
    LivePhoneBridge {id:srv}
    PhoneBook {id:book;live:srv}
    PhoneContacts {id:people;anchors.fill:parent;book:book;selectedNumber:"+12025550194";available:true}
    BridgeMessages {id:messages;anchors.fill:parent;live:srv;visible:false}
    function test_contacts() {
        const edit=findChild(people,"edit-contact")
        verify(edit.enabled);edit.clicked()
        const name=findChild(people,"edit-contact-name"), number=findChild(people,"edit-contact-number")
        compare(name.text,"Fixture");compare(number.text,"+1 202 555 0194")
        name.text="Edited";number.text="+12025550195"
        findChild(people,"edit-contact-save").clicked()
        compare(srv.request.op,"contacts.edit");compare(srv.request.payload.dataId,"11");compare(srv.request.payload.originalName,"Fixture")
        compare(srv.request.payload.name,"Edited");compare(srv.request.payload.updatedAt,123)
        srv.contactEditFinished(false,"Contact changed");verify(name.visible)
        srv.contactEditFinished(true,"")
        findChild(people,"edit-contact-cancel").clicked()
        srv.capabilities={smsDrafts:true,contactEditing:false};verify(!edit.enabled)
    }
    function test_sms() {
        people.visible=false;messages.visible=true
        findChild(messages,"compose-sms").clicked()
        const to=findChild(messages,"sms-recipients"), body=findChild(messages,"sms-body"), review=findChild(messages,"sms-review")
        verify(!review.enabled)
        to.text="+12025550194, +12025550195";to.textEdited();body.text="Fictional multipart draft"
        tryVerify(()=>review.enabled);review.clicked()
        compare(srv.request.op,"sms.compose");compare(srv.request.payload.body,body.text);compare(srv.request.payload.recipients,to.text)
        srv.smsDraftFinished(true,"");verify(messages.feedback.includes("Tap"))
        srv.connected=false;verify(!review.enabled);compare(body.text,"Fictional multipart draft")
    }
}""")
    env = dict(os.environ,QT_QPA_PLATFORM="offscreen",QT_QUICK_BACKEND="software",
               XDG_CONFIG_HOME=str(work/"config"),XDG_DATA_HOME=str(work/"data"),XDG_CACHE_HOME=str(work/"cache"))
    subprocess.run([sys.argv[1],"-input",str(work),"-import",str(work),"-o","-,txt"],env=env,check=True,timeout=25)
