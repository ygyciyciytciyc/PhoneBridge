import Quickshell
import Quickshell.Io

Process {
    id: process
    required property string script
    property list<string> arguments
    signal lineRead(string line)
    command: ["python3", "-B", Quickshell.shellPath("CallApp/" + script), ...process.arguments]
    stdinEnabled: true
    stdout: SplitParser { onRead: line => process.lineRead(line) }
}
