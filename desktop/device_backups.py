#!/usr/bin/env python3
"""Desktop window for versioned device backups."""
from pathlib import Path
import sys
import threading

from PySide6.QtCore import QObject, QSettings, Qt, Signal
from PySide6.QtWidgets import (QApplication, QCheckBox, QComboBox, QFileDialog, QFormLayout,
    QHBoxLayout, QLabel, QLineEdit, QListWidget, QListWidgetItem, QMainWindow, QMessageBox,
    QPushButton, QSpinBox, QTabWidget, QTreeWidget, QTreeWidgetItem, QVBoxLayout, QWidget)

from backup_store import Phone, Repository, ipc

LABELS = {"contact-card":"My contact card", "transfer-policy":"Transfer policy", "journal":"Call journal and handled missed calls",
          "screening-rules":"Personal screening rules", "speed-dial":"Speed dial", "sms-drafts":"SMS drafts", "pinned-clipboard":"Pinned clipboard entries"}
CHECKED = Qt.CheckState.Checked
UNCHECKED = Qt.CheckState.Unchecked
ROLE = Qt.ItemDataRole.UserRole


class Results(QObject):
    done = Signal(object, object)


class Window(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("PhoneBridge · Device backups")
        self.resize(710, 660)
        self.settings = QSettings("PhoneBridge", "DeviceBackups")
        self.result = Results(self)
        self.result.done.connect(self.finished)
        self.worker = None
        self.current_snapshot = ""
        main = QWidget()
        self.setCentralWidget(main)
        self.layout = QVBoxLayout(main)
        form = QFormLayout()
        self.layout.addLayout(form)
        self.devices = QComboBox()
        self.devices.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToContents)
        self.devices.setMinimumContentsLength(20)
        self.repo = QLineEdit(self.settings.value("repository", str(Path.home() / "PhoneBridge Backups")))
        self.secret = QLineEdit()
        self.secret.setEchoMode(QLineEdit.EchoMode.Password)
        form.addRow("Phone", self.row(self.devices, self.button("Refresh", self.reload_devices)))
        form.addRow("Repository", self.row(self.repo, self.button("Browse…", self.browse_repo)))
        form.addRow("Passphrase", self.secret)
        self.tabs = QTabWidget()
        self.layout.addWidget(self.tabs)
        create = self.tab("Back up")
        self.use_files = QCheckBox("Include the folder shared from this phone")
        self.use_files.setChecked(True)
        create.addWidget(self.use_files)
        self.paths = QListWidget()
        self.paths.setMaximumHeight(86)
        self.paths.setToolTip("An empty selection includes the whole shared folder.")
        create.addWidget(self.paths)
        create.addLayout(self.row(self.button("Select subfolder…", self.pick_subfolder),
                                  self.button("Use whole shared folder", self.paths.clear)))
        create.addWidget(QLabel("PhoneBridge records"))
        self.records = QListWidget()
        create.addWidget(self.records)
        create.addLayout(self.row(self.button("Load record collections", self.load_records),
                                  self.button("Create snapshot", self.create)))
        browse = self.tab("Snapshots")
        self.snapshots = QComboBox()
        browse.addLayout(self.row(self.snapshots, self.button("Open repository", self.list_snapshots)))
        self.tree = QTreeWidget()
        self.tree.setHeaderLabels(["Files and records"])
        browse.addWidget(self.tree)
        browse.addLayout(self.row(self.button("Restore to phone…", lambda: self.restore(True)),
                                  self.button("Save selection to PC…", lambda: self.restore(False))))
        policy = self.tab("Retention")
        policy_form = QFormLayout()
        policy.addLayout(policy_form)
        self.counts = []
        for i, caption in enumerate(("Recent snapshots", "Daily snapshots", "Weekly snapshots", "Monthly snapshots")):
            box = QSpinBox()
            box.setRange(1 if i == 0 else 0, 9999)
            self.counts.append(box)
            policy_form.addRow(caption, box)
        policy.addWidget(QLabel("Applied to this phone after each successful snapshot."))
        policy.addWidget(self.button("Save retention policy", self.save_policy))
        policy.addWidget(self.button("Apply retention now…", self.prune))
        policy.addStretch()
        self.status = QLabel()
        self.status.setWordWrap(True)
        self.layout.addWidget(self.status)
        self.snapshots.activated.connect(self.show_snapshot)
        self.devices.currentIndexChanged.connect(self.changed_device)
        self.repo.textChanged.connect(self.clear_archive)
        self.reload_devices()

    def button(self, label, slot):
        button = QPushButton(label)
        button.clicked.connect(slot)
        return button

    def row(self, *widgets):
        row = QHBoxLayout()
        for w in widgets:
            row.addWidget(w)
        return row

    def tab(self, label):
        pane = QWidget()
        self.tabs.addTab(pane, label)
        return QVBoxLayout(pane)

    def clear_archive(self):
        self.current_snapshot = ""
        self.snapshots.clear()
        self.tree.clear()

    def changed_device(self):
        self.records.clear()
        self.paths.clear()
        self.clear_archive()
        for i, box in enumerate(self.counts):
            box.setValue(int(self.settings.value(self.key(i), (7, 7, 4, 6)[i])))

    def key(self, i):
        return f"retention/{self.devices.currentData()}/{i}"

    def save_policy(self):
        for i, box in enumerate(self.counts):
            self.settings.setValue(self.key(i), box.value())
        self.status.setText("Saved retention policy for this phone.")

    def browse_repo(self):
        value = QFileDialog.getExistingDirectory(self, "Choose a backup repository", self.repo.text())
        if value:
            self.repo.setText(value)

    def run(self, message, action, success):
        if self.worker:
            return
        self.status.setText(message)
        self.centralWidget().setEnabled(False)
        self.callback = success
        def work():
            try:
                self.result.done.emit(action(), None)
            except Exception as error:
                self.result.done.emit(None, str(error))
        self.worker = threading.Thread(target=work)
        self.worker.start()

    def finished(self, value, error):
        self.worker = None
        self.centralWidget().setEnabled(True)
        self.status.setText(error or "")
        if error is None:
            self.callback(value)

    def closeEvent(self, event):
        if self.worker:
            self.status.setText("Wait for the current operation to finish before closing this window.")
            event.ignore()
        else:
            event.accept()

    def reload_devices(self):
        old = self.devices.currentData()
        def fill(data):
            self.devices.clear()
            for row in data["devices"]:
                self.devices.addItem(row["label"] + ("" if row["connected"] else " (offline)"), row["id"])
            index = self.devices.findData(old)
            if index >= 0:
                self.devices.setCurrentIndex(index)
        self.run("Reading paired phones…", lambda: ipc("device.list"), fill)

    def session(self):
        return Repository(self.repo.text(), self.secret.text()), Phone(self.devices.currentData() or "")

    def pick_subfolder(self):
        try:
            phone = Phone(self.devices.currentData() or "")
        except ValueError as e:
            self.status.setText(str(e))
            return
        def choose(state):
            root = Path(state["path"])
            value = QFileDialog.getExistingDirectory(self, "Choose a folder on this phone", str(root))
            if value and Path(value).is_relative_to(root):
                path = Path(value).relative_to(root)
                self.use_files.setChecked(True)
                if path == Path("."):
                    self.paths.clear()
                elif not self.paths.findItems(str(path), Qt.MatchFlag.MatchExactly):
                    self.paths.addItem(str(path))
        self.run("Opening the phone folder…", lambda: phone.folder(start=True), choose)

    def load_records(self):
        try:
            phone = Phone(self.devices.currentData() or "")
        except ValueError as e:
            self.status.setText(str(e))
            return
        def fill(kinds):
            self.records.clear()
            for kind in kinds:
                if kind in LABELS:
                    item = QListWidgetItem(LABELS[kind], self.records)
                    item.setData(ROLE, kind)
                    item.setCheckState(CHECKED)
        self.run("Reading available collections…", lambda: phone.record("list")["kinds"], fill)

    def create(self):
        try:
            repo, phone = self.session()
        except ValueError as e:
            self.status.setText(str(e))
            return
        if not (repo.path / "config").exists():
            if QMessageBox.question(self, "Create repository", "Create a new encrypted repository with this passphrase? Keep the passphrase to recover your snapshots.") != QMessageBox.StandardButton.Yes:
                return
        self.settings.setValue("repository", str(repo.path))
        paths = [self.paths.item(i).text() for i in range(self.paths.count())] or [""]
        if not self.use_files.isChecked():
            paths = []
        kinds = [self.records.item(i).data(ROLE) for i in range(self.records.count()) if self.records.item(i).checkState() == CHECKED]
        counts = tuple(int(self.settings.value(self.key(i), (7, 7, 4, 6)[i])) for i in range(4))
        def save():
            summary = repo.backup(phone, paths, kinds)
            label = f"Snapshot {summary['snapshot_id'][:12]} saved · {summary['total_files_processed']} files."
            try:
                repo.retain(phone, counts)
            except ValueError as e:
                return label + " Retention failed: " + str(e)
            return label
        self.run("Creating encrypted snapshot…", save, self.status.setText)

    def list_snapshots(self):
        try:
            repo = Repository(self.repo.text(), self.secret.text())
        except ValueError as e:
            self.status.setText(str(e))
            return
        def fill(rows):
            # Archived phones remain available for export even when the phone has been unpaired.
            for row in rows:
                if self.devices.findData(row["hostname"]) < 0:
                    self.devices.addItem("Archived phone · " + row["hostname"][:10], row["hostname"])
            self.clear_archive()
            for row in rows:
                if row["hostname"] == self.devices.currentData():
                    self.snapshots.addItem(row["time"][:19].replace("T", " ") + " · " + row["id"][:12], row["id"])
            if self.snapshots.count():
                self.show_snapshot()
            else:
                self.status.setText("No snapshots for this phone.")
        self.run("Opening encrypted repository…", repo.snapshots, fill)

    def show_snapshot(self):
        try:
            repo, phone = self.session()
        except ValueError as e:
            self.status.setText(str(e))
            return
        snap = self.snapshots.currentData()
        if not snap:
            return
        def fill(table):
            self.tree.clear()
            self.current_snapshot = snap
            nodes = {"": self.tree.invisibleRootItem()}
            for path in sorted(table, key=lambda p: (p.count("/"), p)):
                parent, _, name = path.rpartition("/")
                item = QTreeWidgetItem(nodes.get(parent, nodes[""]))
                item.setText(0, ("Phone folders" if name == phone.files else "PhoneBridge records") if not parent else name)
                item.setData(0, ROLE, path)
                if table[path] == "dir":
                    item.setFlags(item.flags() | Qt.ItemFlag.ItemIsAutoTristate)
                item.setCheckState(0, UNCHECKED)
                nodes[path] = item
            self.tree.expandToDepth(0)
        self.run("Reading snapshot…", lambda: repo.entries(phone, snap), fill)

    def restore(self, to_phone):
        try:
            repo, phone = self.session()
        except ValueError as e:
            self.status.setText(str(e))
            return
        selected = [item.data(0, ROLE) for item in self.tree.findItems("*", Qt.MatchFlag.MatchWildcard | Qt.MatchFlag.MatchRecursive)
                    if item.checkState(0) == CHECKED]
        if not self.current_snapshot or not selected:
            self.status.setText("Select files, folders, or record collections to restore.")
            return
        dest = None if to_phone else QFileDialog.getExistingDirectory(self, "Save restored selection to a PC folder")
        if not to_phone and not dest:
            return
        if QMessageBox.question(self, "Restore selection", "Replace matching files and the selected record collections at the destination?") != QMessageBox.StandardButton.Yes:
            return
        snap = self.current_snapshot
        self.run("Restoring selection…", lambda: repo.restore(phone, snap, selected, dest),
                 lambda n: self.status.setText(f"Restored {n} files or record collections."))

    def prune(self):
        try:
            repo, phone = self.session()
        except ValueError as e:
            self.status.setText(str(e))
            return
        if QMessageBox.question(self, "Apply retention", "Permanently remove snapshots outside this phone’s retention policy and reclaim unused blocks?") != QMessageBox.StandardButton.Yes:
            return
        self.save_policy()
        counts = tuple(b.value() for b in self.counts)
        self.run("Applying retention…", lambda: repo.retain(phone, counts), lambda _: (self.clear_archive(), self.status.setText("Retention applied.")))


if __name__ == "__main__":
    app = QApplication(sys.argv)
    window = Window()
    window.show()
    sys.exit(app.exec())
