import os
import shutil
import tempfile
import uuid
import warnings

warnings.filterwarnings("ignore", category=DeprecationWarning)
import msilib
from msilib import CAB, Directory, Feature, schema, sequence

ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
DIST_DIR = os.path.join(ROOT_DIR, "desktop", "dist")
ASSETS_DIR = os.path.join(ROOT_DIR, "desktop", "assets")

EXE_PATH = os.path.join(DIST_DIR, "DuckSend.exe")
CFG_PATH = os.path.join(DIST_DIR, "DuckSend.exe.config")
ICO_PATH = os.path.join(ASSETS_DIR, "ducksend.ico")
MSI_PATH = os.path.join(DIST_DIR, "DuckSend-Setup.msi")

PRODUCT_NAME = "DuckSend"
PRODUCT_VERSION = "1.0.0"
MANUFACTURER = "DuckSend"
# Stable UpgradeCode across versions so future MSI builds upgrade cleanly in-place
UPGRADE_CODE = "{D8C5E4A2-7B91-4E3F-9A62-1C8D5F0B2E41}"
COMP_GUID = "{7F3A9B1E-4C82-4D5A-9F21-8E6B3C1D4A90}"


def build_msi():
    if not os.path.isfile(EXE_PATH):
        raise FileNotFoundError(f"Missing compiled executable: {EXE_PATH}")
    if not os.path.isfile(ICO_PATH):
        raise FileNotFoundError(f"Missing icon file: {ICO_PATH}")

    # Stage in an ASCII temp folder so Windows msi.dll / cabarc never trips on Unicode directory names
    work_dir = tempfile.mkdtemp(prefix="ducksend_msi_")
    try:
        staged_dist = os.path.join(work_dir, "dist")
        os.makedirs(staged_dist, exist_ok=True)
        shutil.copy2(EXE_PATH, os.path.join(staged_dist, "DuckSend.exe"))
        has_cfg = os.path.isfile(CFG_PATH)
        if has_cfg:
            shutil.copy2(CFG_PATH, os.path.join(staged_dist, "DuckSend.exe.config"))
        staged_ico = os.path.join(work_dir, "ducksend.ico")
        shutil.copy2(ICO_PATH, staged_ico)
        tmp_msi = os.path.join(work_dir, "DuckSend-Setup.msi")

        product_code = "{" + str(uuid.uuid4()).upper() + "}"

        # Initialize 64-bit MSI database
        msilib.Win64 = True
        db = msilib.init_database(
            tmp_msi,
            schema,
            PRODUCT_NAME,
            product_code,
            PRODUCT_VERSION,
            MANUFACTURER,
        )
        msilib.add_tables(db, sequence)

        # Remove missing-dialog references from InstallUISequence and use clean Windows Basic UI (LIMITUI=1)
        for tbl in ("InstallUISequence", "AdminUISequence"):
            view = db.OpenView(
                f"DELETE FROM {tbl} WHERE Action='FatalError' OR Action='UserExit' OR Action='ExitDialog' OR Action='WelcomeDlg'"
            )
            view.Execute(None)
            view.Close()

        # Core MSI properties (Add/Remove Programs metadata, per-machine install, native clean UI)
        msilib.add_data(
            db,
            "Property",
            [
                ("UpgradeCode", UPGRADE_CODE),
                ("ALLUSERS", "1"),
                ("LIMITUI", "1"),
                ("ARPNOMODIFY", "1"),
                ("ARPNOREPAIR", "1"),
                ("ARPPRODUCTICON", "DuckSendIcon.ico"),
                ("ARPCOMMENTS", "Minimalist Fast File Sharing for Windows & Android"),
            ],
        )

        # Major upgrade support
        msilib.add_data(
            db,
            "Upgrade",
            [
                (UPGRADE_CODE, "0.0.1", PRODUCT_VERSION, None, 257, None, "OLDPRODUCTS"),
                (UPGRADE_CODE, PRODUCT_VERSION, None, None, 2, None, "NEWPRODUCTFOUND"),
            ],
        )

        # Embed icon for shortcuts and Add/Remove Programs
        msilib.add_data(
            db,
            "Icon",
            [("DuckSendIcon.ico", msilib.Binary(staged_ico))],
        )

        # Directory hierarchy
        cab = CAB("ducksend")
        root = Directory(db, cab, None, staged_dist, "TARGETDIR", "SourceDir")
        pf64 = Directory(db, cab, root, ".", "ProgramFiles64Folder", ".")
        install_dir = Directory(db, cab, pf64, ".", "INSTALLDIR", "DuckSend")
        Directory(db, cab, root, ".", "ProgramMenuFolder", ".")
        Directory(db, cab, root, ".", "DesktopFolder", ".")
        Directory(db, cab, root, ".", "System64Folder", ".")

        # Main feature
        feature = Feature(
            db,
            "DefaultFeature",
            "DuckSend",
            "DuckSend Desktop Application for Windows",
            1,
            directory="INSTALLDIR",
        )
        feature.set_current()

        # Main 64-bit component + files
        install_dir.start_component(
            "DuckSendMainComp",
            feature,
            flags=256,  # msidbComponentAttributes64bit
            keyfile="DuckSend.exe",
            uuid=COMP_GUID,
        )
        exe_file_id = install_dir.add_file("DuckSend.exe")
        if has_cfg:
            install_dir.add_file("DuckSend.exe.config")

        # Start Menu & Desktop Shortcuts
        msilib.add_data(
            db,
            "Shortcut",
            [
                (
                    "StartMenuShortcut",
                    "ProgramMenuFolder",
                    "DuckSend|DuckSend",
                    "DuckSendMainComp",
                    f"[#{exe_file_id}]",
                    None,
                    "Minimalist Fast File Sharing for Windows & Android",
                    0,
                    "DuckSendIcon.ico",
                    0,
                    None,
                    "INSTALLDIR",
                ),
                (
                    "DesktopShortcut",
                    "DesktopFolder",
                    "DuckSend|DuckSend",
                    "DuckSendMainComp",
                    f"[#{exe_file_id}]",
                    None,
                    "Minimalist Fast File Sharing for Windows & Android",
                    0,
                    "DuckSendIcon.ico",
                    0,
                    None,
                    "INSTALLDIR",
                ),
            ],
        )

        # CustomActions: allow DuckSend.exe for ANY directly-attached local subnet (Private/Public,
        # e.g. Ethernet LAN, Wi-Fi, Windows Mobile Hotspot 192.168.137.x, Android Hotspot/USB Tethering)
        # while blocking external/routed traffic via remoteip=localsubnet.
        # Type 3170 = Exe in Directory (34) + Continue on error (64) + Deferred InScript (1024) + NoImpersonate/Elevated (2048)
        msilib.add_data(
            db,
            "CustomAction",
            [
                (
                    "AddFirewallRule",
                    3170,
                    "System64Folder",
                    'netsh.exe advfirewall firewall add rule name="DuckSend" dir=in action=allow program="[INSTALLDIR]DuckSend.exe" remoteip=localsubnet enable=yes profile=any',
                ),
                (
                    "RemoveFirewallRule",
                    3170,
                    "System64Folder",
                    'netsh.exe advfirewall firewall delete rule name="DuckSend" program="[INSTALLDIR]DuckSend.exe"',
                ),
            ],
        )

        # Ensure RemoveExistingProducts is scheduled, plus Firewall rules before InstallFinalize (6600)
        existing_actions = set()
        view = db.OpenView("SELECT Action FROM InstallExecuteSequence")
        view.Execute(None)
        while True:
            rec = view.Fetch()
            if not rec:
                break
            existing_actions.add(rec.GetString(1))
        view.Close()

        seq_rows = [
            ("AddFirewallRule", "NOT REMOVE", 6500),
            ("RemoveFirewallRule", 'REMOVE="ALL"', 3500),
        ]
        if "RemoveExistingProducts" not in existing_actions:
            seq_rows.append(("RemoveExistingProducts", None, 1525))

        msilib.add_data(db, "InstallExecuteSequence", seq_rows)

        cab.commit(db)
        db.Commit()
        db.Close()

        os.makedirs(DIST_DIR, exist_ok=True)
        if os.path.exists(MSI_PATH):
            os.remove(MSI_PATH)
        shutil.copy2(tmp_msi, MSI_PATH)

        size_kb = os.path.getsize(MSI_PATH) / 1024.0
        print(f"MSI_BUILT_OK: {MSI_PATH} ({size_kb:.1f} KB)")
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)


if __name__ == "__main__":
    build_msi()
