"""Local trust store, content-addressed audio/photos, and atomic phone snapshots."""
import base64
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import time
import uuid

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def unpack(value):
    return base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))


def secure_write(path, data):
    tmp = path.with_name(path.name + ".tmp")
    with open(tmp, "wb", opener=lambda name, flags: os.open(name, flags, 0o600)) as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    tmp.replace(path)


class Store:
    def __init__(self, path):
        self.home = Path(path)
        self.home.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.db = sqlite3.connect(self.home / "bridge.sqlite")
        self.db.executescript("""
            PRAGMA journal_mode=WAL;
            CREATE TABLE IF NOT EXISTS config(k TEXT PRIMARY KEY, v TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS phone(pub TEXT PRIMARY KEY, label TEXT, bt TEXT DEFAULT '');
            CREATE TABLE IF NOT EXISTS records(pub TEXT, kind TEXT, id TEXT, body TEXT, PRIMARY KEY(pub,kind,id));
            CREATE TABLE IF NOT EXISTS blobs(pub TEXT, hash TEXT, PRIMARY KEY(pub,hash));
            CREATE TABLE IF NOT EXISTS mailbox(pub TEXT, id TEXT, body TEXT, PRIMARY KEY(pub,id));
        """)
        if not self.get("id"):
            self.set("id", str(uuid.uuid4()))
        self.cert, self.key = self.home/"identity.pem", self.home/"identity.key"
        if not self.key.exists() and not self.cert.exists():
            key = ec.generate_private_key(ec.SECP256R1())
            now = dt.datetime.now(dt.timezone.utc)
            subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "PhoneBridge desktop")])
            cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject).public_key(key.public_key())
                    .serial_number(x509.random_serial_number()).not_valid_before(now-dt.timedelta(minutes=5))
                    .not_valid_after(now+dt.timedelta(days=1825)).sign(key,hashes.SHA256()))
            secure_write(self.key,key.private_bytes(serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,serialization.NoEncryption()))
            secure_write(self.cert,cert.public_bytes(serialization.Encoding.PEM))
        cert = x509.load_pem_x509_certificate(self.cert.read_bytes())
        pub = cert.public_key().public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)
        self.pin = b64(hashlib.sha256(pub).digest())
        self.invite_hash, self.invite_end = b"", 0.0
        self.transfers = {}

    def get(self,k):
        row = self.db.execute("SELECT v FROM config WHERE k=?",(k,)).fetchone()
        return row[0] if row else ""

    def set(self,k,v):
        with self.db:
            self.db.execute("INSERT OR REPLACE INTO config VALUES(?,?)",(k,v))

    def invitation(self):
        token = b64(secrets.token_bytes(32))
        self.invite_hash = hashlib.sha256(token.encode()).digest()
        self.invite_end = time.monotonic()+180
        return token

    def authenticate(self, proof, nonce):
        der = proof.get("publicKey","")
        if not isinstance(der,str) or len(der)>256 or proof.get("desktop")!=self.get("id"):
            raise ValueError("Invalid identity")
        key = serialization.load_der_public_key(unpack(der))
        if not isinstance(key,ec.EllipticCurvePublicKey) or not isinstance(key.curve,ec.SECP256R1):
            raise ValueError("Invalid key")
        canonical = f"PhoneBridge/1\n{self.get('id')}\n{nonce}\n{der}".encode()
        key.verify(unpack(proof["signature"]),canonical,ec.ECDSA(hashes.SHA256()))
        known = self.db.execute("SELECT 1 FROM phone WHERE pub=?",(der,)).fetchone()
        if not known:
            supplied = hashlib.sha256(str(proof.get("invite","")).encode()).digest()
            if time.monotonic()>self.invite_end or not secrets.compare_digest(supplied,self.invite_hash):
                raise ValueError("Pairing invitation required")
            self.invite_hash, self.invite_end = b"",0
            with self.db:
                self.db.execute("INSERT INTO phone(pub,label) VALUES(?,?)",(der,"Android phone"))
        return der

    def revoke(self, pub):
        with self.db:
            self.db.execute("DELETE FROM phone WHERE pub=?",(pub,))
            self.db.execute("DELETE FROM records WHERE pub=?",(pub,))
            self.db.execute("DELETE FROM blobs WHERE pub=?",(pub,))
        self.reset()
        folder=self.home/"assets"
        if folder.is_dir():
            for asset in folder.iterdir():
                if re.fullmatch(r"[A-Za-z0-9_-]{43}", asset.name) and not self.db.execute("SELECT 1 FROM blobs WHERE hash=?",(asset.name,)).fetchone():
                    asset.unlink(missing_ok=True)

    def has_blob(self,pub,h):
        return bool(self.db.execute("SELECT 1 FROM blobs WHERE pub=? AND hash=?",(pub,h)).fetchone()) and (self.home/"assets"/h).is_file()

    def asset(self,pub,offer,frame):
        if not offer or len(frame)!=35+offer["size"] or frame[:3]!=b"PB1":
            raise ValueError("Invalid binary frame")
        raw=frame[35:]
        sha=hashlib.sha256(raw).digest()
        if frame[3:35]!=sha or b64(sha)!=offer["hash"]:
            raise ValueError("Invalid digest")
        folder=self.home/"assets"; folder.mkdir(mode=0o700,exist_ok=True)
        secure_write(folder/offer["hash"], raw)
        with self.db:
            self.db.execute("INSERT OR IGNORE INTO blobs VALUES(?,?)",(pub,offer["hash"]))

    def reset(self):
        self.transfers.clear()

    def sync(self,pub,kind,p):
        tx, stage = p["tx"], p["stage"]
        uuid.UUID(tx)
        if stage=="begin":
            self.transfers[kind]={"tx":tx,"full":p.get("full") is True,"rows":{},"deleted":set()}
            return
        t=self.transfers.get(kind)
        if not t or t["tx"]!=tx:
            raise ValueError("Unknown transaction")
        if stage=="rows":
            if len(p["rows"])>50: raise ValueError("Oversized batch")
            for row in p["rows"]:
                ident=row["id"]
                if not isinstance(ident,str) or len(ident)>2048: raise ValueError("Invalid record")
                t["rows"][ident]=json.dumps(row,ensure_ascii=False)
        elif stage=="delete":
            t["deleted"].update(p["ids"])
        elif stage=="commit":
            with self.db:
                if t["full"]: self.db.execute("DELETE FROM records WHERE pub=? AND kind=?",(pub,kind))
                self.db.executemany("DELETE FROM records WHERE pub=? AND kind=? AND id=?",((pub,kind,i) for i in t["deleted"]))
                self.db.executemany("INSERT OR REPLACE INTO records VALUES(?,?,?,?)",((pub,kind,i,row) for i,row in t["rows"].items()))
            del self.transfers[kind]
        else:
            raise ValueError("Unknown stage")
        if len(t["rows"])+len(t["deleted"])>200000: raise ValueError("Too many records")

    def rows(self,pub,kind):
        return [json.loads(row[0]) for row in self.db.execute("SELECT body FROM records WHERE pub=? AND kind=?",(pub,kind))]

    def record_voicemail(self,pub,call,filename,seconds):
        if not re.fullmatch(r"[0-9]+[.]wav",filename):raise ValueError("Invalid voicemail file")
        row={"id":filename,"at":int(time.time()*1000),"seconds":seconds,"number":call.get("number"),"name":call.get("contactName")}
        with self.db:self.db.execute("INSERT OR REPLACE INTO mailbox VALUES(?,?,?)",(pub,filename,json.dumps(row)))

    def mailbox(self,pub):
        return [json.loads(r[0]) for r in self.db.execute("SELECT body FROM mailbox WHERE pub=? ORDER BY id DESC",(pub,))]
