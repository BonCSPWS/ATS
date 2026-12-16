"""Локальная служба торговой конторы. Python 3.12+, внешние пакеты не нужны."""

import argparse
from contextlib import closing, contextmanager, redirect_stderr, redirect_stdout
from datetime import date, datetime, timedelta, timezone
from getpass import getpass
from hashlib import scrypt, sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import secrets
import sqlite3
import ssl
from threading import BoundedSemaphore, Lock
from time import monotonic, time
import traceback
import uuid


ROOT = Path(__file__).resolve().parent
EMPLOYEES = ("warehouse", "owner")
CONTAINERS = ("chest", "trapped_chest", "double_chest", "double_trapped_chest", "barrel", "shulker_box")
IDENTIFIER = re.compile(r"[a-z0-9._-]+:[a-z0-9/._-]+\Z")
PLAYER_LOGIN = re.compile(r"[A-Za-z0-9_]{3,16}\Z")
ACCESS_TOKEN = re.compile(r"[A-Za-z0-9_-]{43}\Z")
SESSION_SECONDS = 12 * 60 * 60
CATEGORIES = ("stone", "earth", "loose", "wood", "crafted", "nether", "end", "special")
PRICE_LIMIT = 10_000_000
PRODUCT_COLUMNS = {
    "category": "TEXT NOT NULL DEFAULT 'special'",
    "stack_size": "INTEGER NOT NULL DEFAULT 64 CHECK(stack_size BETWEEN 1 AND 99)",
    "stack_price": "INTEGER CHECK(stack_price >= 0)",
    "shulker_price": "INTEGER CHECK(shulker_price >= 0)",
    "unit_sale": "INTEGER NOT NULL DEFAULT 1 CHECK(unit_sale IN (0,1))",
}
SCHEMA = """
CREATE TABLE IF NOT EXISTS accounts (
    id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE COLLATE NOCASE,
    role TEXT NOT NULL CHECK(role IN ('customer','warehouse','owner')),
    token_hash BLOB UNIQUE
);
CREATE TABLE IF NOT EXISTS organizations (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    name_key TEXT NOT NULL UNIQUE,
    owner INTEGER NOT NULL UNIQUE REFERENCES accounts(id),
    owner_nickname TEXT
);
CREATE TABLE IF NOT EXISTS office_state (
    id INTEGER PRIMARY KEY CHECK(id=1), revision TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS credentials (
    account INTEGER PRIMARY KEY REFERENCES accounts(id),
    login TEXT NOT NULL UNIQUE COLLATE NOCASE,
    salt BLOB, verifier BLOB,
    CHECK((salt IS NULL) = (verifier IS NULL))
);
CREATE TABLE IF NOT EXISTS sessions (
    token_hash BLOB PRIMARY KEY,
    account INTEGER NOT NULL REFERENCES accounts(id),
    expires INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS session_account ON sessions(account);
CREATE INDEX IF NOT EXISTS session_expiry ON sessions(expires);
CREATE TABLE IF NOT EXISTS warehouses (
    id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE COLLATE NOCASE
);
CREATE TABLE IF NOT EXISTS containers (
    id TEXT PRIMARY KEY, server TEXT NOT NULL, dimension TEXT NOT NULL,
    x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
    kind TEXT NOT NULL, name TEXT NOT NULL, warehouse INTEGER NOT NULL REFERENCES warehouses(id),
    created TEXT NOT NULL, responsible INTEGER NOT NULL REFERENCES accounts(id),
    scanned TEXT, revision INTEGER NOT NULL DEFAULT 0,
    UNIQUE(server, dimension, x, y, z)
);
CREATE TABLE IF NOT EXISTS inventory (
    container TEXT NOT NULL REFERENCES containers(id), item TEXT NOT NULL, components TEXT NOT NULL,
    quantity INTEGER NOT NULL CHECK(quantity > 0), max_stack INTEGER NOT NULL, display_name TEXT NOT NULL DEFAULT '',
    PRIMARY KEY(container, item, components)
);
CREATE TABLE IF NOT EXISTS products (
    id INTEGER PRIMARY KEY, item TEXT NOT NULL, components TEXT NOT NULL,
    name TEXT NOT NULL, description TEXT NOT NULL, price INTEGER NOT NULL CHECK(price >= 0),
    active INTEGER NOT NULL CHECK(active IN (0,1)), UNIQUE(item, components)
);
CREATE TABLE IF NOT EXISTS orders (
    id INTEGER PRIMARY KEY, customer INTEGER NOT NULL REFERENCES accounts(id),
    request TEXT NOT NULL, status TEXT NOT NULL, created TEXT NOT NULL, updated TEXT NOT NULL,
    total INTEGER NOT NULL, UNIQUE(customer, request)
);
CREATE TABLE IF NOT EXISTS order_lines (
    order_id INTEGER REFERENCES orders(id), product INTEGER REFERENCES products(id),
    name TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity > 0), price INTEGER NOT NULL,
    PRIMARY KEY(order_id, product)
);
CREATE TABLE IF NOT EXISTS allocations (
    order_id INTEGER NOT NULL, product INTEGER NOT NULL,
    container TEXT NOT NULL REFERENCES containers(id),
    quantity INTEGER NOT NULL CHECK(quantity > 0),
    before_quantity INTEGER, before_revision INTEGER,
    PRIMARY KEY(order_id, product, container),
    FOREIGN KEY(order_id, product) REFERENCES order_lines(order_id, product)
);
CREATE TABLE IF NOT EXISTS purchase_requests (
    id INTEGER PRIMARY KEY, buyer INTEGER NOT NULL REFERENCES accounts(id), request TEXT NOT NULL,
    item TEXT NOT NULL, components TEXT NOT NULL, name TEXT NOT NULL, note TEXT NOT NULL,
    price INTEGER NOT NULL CHECK(price > 0), target INTEGER CHECK(target > 0),
    status TEXT NOT NULL CHECK(status IN ('open','filled','closed')), created TEXT NOT NULL,
    UNIQUE(buyer,request)
);
CREATE TABLE IF NOT EXISTS purchase_deliveries (
    id INTEGER PRIMARY KEY, purchase INTEGER NOT NULL REFERENCES purchase_requests(id),
    seller INTEGER NOT NULL REFERENCES accounts(id), organization INTEGER NOT NULL REFERENCES organizations(id),
    request TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity > 0),
    status TEXT NOT NULL CHECK(status IN ('pending','received','declined','cancelled')), created TEXT NOT NULL,
    received_at TEXT,
    UNIQUE(seller,request)
);
CREATE INDEX IF NOT EXISTS purchase_status ON purchase_requests(status,id);
CREATE INDEX IF NOT EXISTS delivery_purchase ON purchase_deliveries(purchase,status,id);
CREATE INDEX IF NOT EXISTS delivery_organization ON purchase_deliveries(organization,purchase);
CREATE TABLE IF NOT EXISTS organization_reviews (
    id INTEGER PRIMARY KEY, organization INTEGER NOT NULL REFERENCES organizations(id),
    author INTEGER NOT NULL REFERENCES accounts(id), order_id INTEGER UNIQUE REFERENCES orders(id),
    delivery_id INTEGER UNIQUE REFERENCES purchase_deliveries(id), rating INTEGER NOT NULL CHECK(rating BETWEEN 1 AND 5),
    comment TEXT NOT NULL, created TEXT NOT NULL,
    CHECK((order_id IS NULL) <> (delivery_id IS NULL))
);
CREATE INDEX IF NOT EXISTS reviews_organization ON organization_reviews(organization,id);
CREATE TABLE IF NOT EXISTS catalog_visits (
    id INTEGER PRIMARY KEY, organization INTEGER NOT NULL REFERENCES organizations(id),
    viewer INTEGER NOT NULL REFERENCES accounts(id), viewed INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS visits_by_organization ON catalog_visits(organization,id);
CREATE INDEX IF NOT EXISTS visits_by_viewer ON catalog_visits(organization,viewer,viewed);
CREATE TABLE IF NOT EXISTS audit (
    id INTEGER PRIMARY KEY, at TEXT NOT NULL, actor INTEGER REFERENCES accounts(id),
    action TEXT NOT NULL, subject TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS inventory_sku ON inventory(item, components);
CREATE INDEX IF NOT EXISTS order_customer ON orders(customer, id);
CREATE INDEX IF NOT EXISTS order_line_product ON order_lines(product);
CREATE INDEX IF NOT EXISTS allocation_bin ON allocations(product, container);
"""

RESERVED_BINS = """
CREATE VIEW IF NOT EXISTS reserved_bins AS
SELECT a.product,a.container,sum(a.quantity) AS quantity
FROM allocations a JOIN orders o ON o.id=a.order_id
WHERE o.status IN ('new','processing') GROUP BY a.product,a.container
"""

PRODUCT_BINS = """
CREATE VIEW IF NOT EXISTS product_bins AS
SELECT p.id AS product,i.container,i.quantity,max(0,i.quantity-coalesce(r.quantity,0)) AS available
FROM products p JOIN inventory i ON i.item=p.item AND i.components=p.components
JOIN containers c ON c.id=i.container JOIN warehouses w ON w.id=c.warehouse AND w.organization=p.organization
LEFT JOIN reserved_bins r ON r.product=p.id AND r.container=i.container
"""

PRODUCTS = """
SELECT p.*,
  coalesce((SELECT sum(b.quantity) FROM product_bins b WHERE b.product=p.id),0) AS counted,
  coalesce((SELECT sum(r.quantity) FROM reserved_bins r WHERE r.product=p.id),0) AS reserved,
  coalesce((SELECT sum(b.available) FROM product_bins b WHERE b.product=p.id),0) AS available
FROM products p
"""


class Problem(Exception):
    def __init__(self, status, message):
        self.status = status
        self.message = message


def bad(message):
    raise Problem(400, message)


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def string(data, key, limit, required=True):
    value = data.get(key, "")
    if not isinstance(value, str):
        bad(f"Неверное поле «{key}».")
    value = value.strip()
    if len(value) > limit or (required and not value) or any(ord(char) < 32 for char in value):
        bad(f"Неверное поле «{key}».")
    return value


def integer(data, key, low, high):
    value = data.get(key)
    if type(value) is not int or not low <= value <= high:
        bad(f"Неверное число в поле «{key}».")
    return value


def identifier(data, key):
    value = string(data, key, 160)
    if not IDENTIFIER.fullmatch(value):
        bad(f"Неверный игровой идентификатор «{key}».")
    return value


def canonical_components(data):
    value = data.get("components", {})
    if not isinstance(value, dict):
        bad("Компоненты предмета должны быть объектом JSON.")
    result = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)
    if len(result.encode("utf-8")) > 16_384:
        bad("Слишком много данных в компонентах предмета.")
    return result


def location(data):
    server = string(data, "server", 255).lower()
    if any(char.isspace() for char in server):
        bad("Недопустимый адрес игрового сервера.")
    return (server, identifier(data, "dimension"), integer(data, "x", -30_000_000, 30_000_000),
            integer(data, "y", -4096, 4096), integer(data, "z", -30_000_000, 30_000_000))


def permit(account, roles):
    if account["role"] not in roles:
        raise Problem(403, "У вашей учётной записи нет доступа к этой операции.")


def require_row(row, message):
    if row is None:
        raise Problem(404, message)
    return row


def token_hash(token):
    return sha256(token.encode("ascii")).digest()


def record(db, actor, action, subject):
    db.execute("INSERT INTO audit(at,actor,action,subject) VALUES (?,?,?,?)", (now(), actor, action, str(subject)))
    db.execute("UPDATE office_state SET revision=? WHERE id=1", (uuid.uuid4().hex,))


def account_token(db, name, role, organization=None):
    if db.execute("SELECT 1 FROM credentials WHERE login=?", (name,)).fetchone():
        raise Problem(409, "Имя уже используется.")
    token = secrets.token_urlsafe(32)
    try:
        row = db.execute("INSERT INTO accounts(name,role,token_hash,organization) VALUES (?,?,?,?)",
                         (name, role, token_hash(token), organization))
    except sqlite3.IntegrityError:
        raise Problem(409, "Имя уже используется.") from None
    return {"id": row.lastrowid, "name": name, "role": role, "token": token}


@contextmanager
def database(path, write=False):
    db = sqlite3.connect(path, timeout=8, isolation_level=None)
    try:
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
        yield db
        db.commit()
    finally:
        db.close()


def initialize(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(path)
    try:
        db.execute("PRAGMA journal_mode=WAL")
        db.executescript(SCHEMA)
        db.execute("BEGIN IMMEDIATE")
        db.execute("INSERT OR IGNORE INTO office_state(id,revision) VALUES (1,?)", (uuid.uuid4().hex,))
        if "owner_nickname" not in {row[1] for row in db.execute("PRAGMA table_info(organizations)")}:
            db.execute("ALTER TABLE organizations ADD COLUMN owner_nickname TEXT")
        known = {row[1] for row in db.execute("PRAGMA table_info(products)")}
        for column, definition in PRODUCT_COLUMNS.items():
            if column not in known:
                db.execute(f"ALTER TABLE products ADD COLUMN {column} {definition}")
        if "line_total" not in {row[1] for row in db.execute("PRAGMA table_info(order_lines)")}:
            db.execute("ALTER TABLE order_lines ADD COLUMN line_total INTEGER CHECK(line_total >= 0)")
        if "display_name" not in {row[1] for row in db.execute("PRAGMA table_info(inventory)")}:
            db.execute("ALTER TABLE inventory ADD COLUMN display_name TEXT NOT NULL DEFAULT ''")
        if "owner" not in {row[1] for row in db.execute("PRAGMA table_info(warehouses)")}:
            db.execute("ALTER TABLE warehouses ADD COLUMN owner INTEGER REFERENCES accounts(id)")
            db.execute("""
                UPDATE warehouses SET owner=coalesce(
                    (SELECT a.id FROM audit r JOIN accounts a ON a.id=r.actor
                     WHERE r.action='admin/warehouse' AND r.subject=CAST(warehouses.id AS TEXT)
                       AND a.role='owner' ORDER BY r.id LIMIT 1),
                    (SELECT min(id) FROM accounts WHERE role='owner' HAVING count(*)=1)
                )
                """)
        if "organization" not in {row[1] for row in db.execute("PRAGMA table_info(products)")}:
            migrate_organizations(db)
        account_columns = {row[1] for row in db.execute("PRAGMA table_info(accounts)")}
        if "buyer_mode" not in account_columns:
            db.execute("ALTER TABLE accounts ADD COLUMN buyer_mode INTEGER NOT NULL DEFAULT 0 CHECK(buyer_mode IN (0,1))")
            db.execute("ALTER TABLE accounts ADD COLUMN buyer_organization INTEGER REFERENCES organizations(id)")
        if "received_at" not in {row[1] for row in db.execute("PRAGMA table_info(purchase_deliveries)")}:
            db.execute("ALTER TABLE purchase_deliveries ADD COLUMN received_at TEXT")
            db.execute("""
                WITH receipts AS (SELECT subject,max(at) AS stamp FROM audit WHERE action='purchase.received' GROUP BY subject)
                UPDATE purchase_deliveries AS d SET received_at=r.stamp
                FROM receipts r WHERE d.status='received' AND r.subject=CAST(d.id AS TEXT)
                """)
        db.execute("""
            UPDATE organizations SET owner_nickname=(SELECT login FROM credentials WHERE account=organizations.owner)
            WHERE owner_nickname IS NULL AND owner IN (SELECT account FROM credentials)
            """)
        db.execute(RESERVED_BINS)
        db.execute(PRODUCT_BINS)
        db.execute("CREATE INDEX IF NOT EXISTS accounts_organization ON accounts(organization)")
        db.execute("CREATE INDEX IF NOT EXISTS orders_organization ON orders(organization,id)")
        db.commit()
    finally:
        db.close()


def migrate_organizations(db):
    director = db.execute("SELECT id FROM accounts WHERE role='owner' ORDER BY id LIMIT 1").fetchone()
    organization = None
    if director is not None:
        organization = db.execute("INSERT INTO organizations(name,name_key,owner) VALUES ('АТС','атс',?)",
                                  (director[0],)).lastrowid
    elif any(db.execute(f"SELECT 1 FROM {table} LIMIT 1").fetchone()
             for table in ("products", "warehouses", "orders", "accounts")):
        raise RuntimeError("В старой базе есть записи, но нет директора для переноса в организацию.")
    db.execute("ALTER TABLE accounts ADD COLUMN organization INTEGER REFERENCES organizations(id)")
    db.execute("ALTER TABLE orders ADD COLUMN organization INTEGER REFERENCES organizations(id)")
    if organization is not None:
        db.execute("UPDATE accounts SET organization=? WHERE role<>'owner' OR id=?", (organization, director[0]))
        db.execute("UPDATE orders SET organization=?", (organization,))
    db.execute("DROP VIEW IF EXISTS product_bins")
    db.execute("""
        CREATE TABLE organization_warehouses (
            id INTEGER PRIMARY KEY, name TEXT NOT NULL COLLATE NOCASE,
            owner INTEGER REFERENCES accounts(id),
            organization INTEGER NOT NULL REFERENCES organizations(id),
            UNIQUE(organization,name)
        )
        """)
    db.execute("""
        INSERT INTO organization_warehouses(id,name,owner,organization)
        SELECT w.id,w.name,CASE WHEN a.organization=? THEN w.owner ELSE ? END,?
        FROM warehouses w LEFT JOIN accounts a ON a.id=w.owner
        """, (organization, director[0] if director else None, organization))
    db.execute("DROP TABLE warehouses")
    db.execute("ALTER TABLE organization_warehouses RENAME TO warehouses")
    db.execute("""
        CREATE TABLE organization_products (
            id INTEGER PRIMARY KEY, item TEXT NOT NULL, components TEXT NOT NULL,
            name TEXT NOT NULL, description TEXT NOT NULL, price INTEGER NOT NULL CHECK(price >= 0),
            active INTEGER NOT NULL CHECK(active IN (0,1)),
            category TEXT NOT NULL DEFAULT 'special',
            stack_size INTEGER NOT NULL DEFAULT 64 CHECK(stack_size BETWEEN 1 AND 99),
            stack_price INTEGER CHECK(stack_price >= 0), shulker_price INTEGER CHECK(shulker_price >= 0),
            unit_sale INTEGER NOT NULL DEFAULT 1 CHECK(unit_sale IN (0,1)),
            organization INTEGER NOT NULL REFERENCES organizations(id),
            UNIQUE(organization,item,components)
        )
        """)
    fields = "id,item,components,name,description,price,active,category,stack_size,stack_price,shulker_price,unit_sale"
    db.execute(f"INSERT INTO organization_products({fields},organization) SELECT {fields},? FROM products", (organization,))
    db.execute("DROP TABLE products")
    db.execute("ALTER TABLE organization_products RENAME TO products")
    if db.execute("PRAGMA foreign_key_check").fetchone():
        raise RuntimeError("Ссылки на организации не прошли проверку после переноса.")


def backup_database(path, destination):
    source_uri = path.resolve(strict=True).as_uri() + "?mode=ro"
    destination.parent.mkdir(parents=True, exist_ok=True)
    with destination.open("xb"):
        pass
    try:
        with closing(sqlite3.connect(source_uri, uri=True)) as source, closing(sqlite3.connect(destination)) as copy:
            source.backup(copy)
            if copy.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
                raise Problem(500, "Копия SQLite не прошла проверку целостности.")
    except Exception:
        destination.unlink(missing_ok=True)
        raise


def password_data(data, enrolling):
    login = data.get("login")
    if not isinstance(login, str) or not PLAYER_LOGIN.fullmatch(login):
        bad("Логин должен совпадать с ником Minecraft.")
    password = data.get("password")
    if not isinstance(password, str) or not 1 <= len(password) <= 128:
        bad("Введите пароль длиной до 128 символов.")
    if enrolling and (len(password) < 6 or password.isspace()):
        bad("Пароль должен содержать от 6 до 128 символов.")
    return login, password.encode("utf-8")


def password_verifier(password, salt):
    return scrypt(password, salt=salt, n=2**16, r=8, p=1, maxmem=80 * 1024**2, dklen=32)


ACCOUNT_PROFILE = """
SELECT a.id,a.name,CASE WHEN a.buyer_mode=1 THEN 'customer' ELSE a.role END AS role,
       CASE WHEN a.buyer_mode=1 THEN coalesce(a.buyer_organization,a.organization) ELSE a.organization END AS organization
FROM accounts a
"""


def issue_session(db, account_id):
    token = secrets.token_urlsafe(32)
    issued = int(time())
    db.execute("DELETE FROM sessions WHERE expires<=?", (issued,))
    db.execute("INSERT INTO sessions(token_hash,account,expires) VALUES (?,?,?)",
               (token_hash(token), account_id, issued + SESSION_SECONDS))
    account = db.execute(ACCOUNT_PROFILE + " WHERE a.id=?", (account_id,)).fetchone()
    return dict(account) | {"token": token}


def switch_role(db, account, data):
    role = string(data, "role", 16)
    if role not in ("customer", "owner"):
        bad("Выберите роль покупателя или директора.")
    key = account["id"]
    base = db.execute("SELECT a.role FROM accounts a JOIN credentials c ON c.account=a.id "
                      "WHERE a.id=? AND c.verifier IS NOT NULL", (key,)).fetchone()
    if base is None or base["role"] == "warehouse":
        raise Problem(403, "Переключение доступно покупателям и директорам с паролем.")
    if role != account["role"]:
        if base["role"] == "customer":
            db.execute("UPDATE accounts SET role='owner',buyer_organization=organization,organization=NULL WHERE id=?", (key,))
        else:
            db.execute("UPDATE accounts SET buyer_mode=? WHERE id=?", (role == "customer", key))
        record(db, key, "account.role_changed", role)
    db.execute("DELETE FROM sessions WHERE account=?", (key,))
    return issue_session(db, key)


def save_credentials(db, account, login, salt, verifier):
    previous = db.execute("SELECT login FROM credentials WHERE account=?", (account,)).fetchone()
    if previous is not None and previous["login"].lower() != login.lower():
        raise Problem(409, "У этой учётной записи уже другой игровой логин.")
    if db.execute("SELECT 1 FROM accounts WHERE name=? AND id<>?", (login, account)).fetchone():
        raise Problem(409, "Этот ник уже занят. Если у вас есть ключ, привяжите его на вкладке регистрации.")
    try:
        db.execute("INSERT INTO credentials(account,login,salt,verifier) VALUES (?,?,?,?) "
                   "ON CONFLICT(account) DO UPDATE SET salt=excluded.salt,verifier=excluded.verifier",
                   (account, login, salt, verifier))
    except sqlite3.IntegrityError:
        raise Problem(409, "Этот ник уже зарегистрирован. Используйте обычный вход.") from None
    db.execute("UPDATE organizations SET owner_nickname=? WHERE owner=?", (login, account))
    db.execute("DELETE FROM sessions WHERE account=?", (account,))


def reset_access(db, account, token):
    db.execute("UPDATE credentials SET salt=NULL,verifier=NULL WHERE account=?", (account,))
    db.execute("DELETE FROM sessions WHERE account=?", (account,))
    db.execute("UPDATE accounts SET token_hash=? WHERE id=?", (token_hash(token) if token else None, account))


def enroll(db, login, salt, verifier, key, registration_type):
    first_registration = True
    if key:
        account = db.execute("SELECT id,name,role FROM accounts WHERE token_hash=?", (token_hash(key),)).fetchone()
        if account is None:
            raise Problem(401, "Ключ доступа недействителен или уже использован.")
        credentials = db.execute("SELECT verifier FROM credentials WHERE account=?", (account["id"],)).fetchone()
        if credentials is not None and credentials["verifier"] is not None:
            raise Problem(409, "У этой учётной записи уже задан пароль.")
        first_registration = credentials is None
    else:
        role = "owner" if registration_type == "director" else "customer"
        try:
            key_id = db.execute("INSERT INTO accounts(name,role) VALUES (?,?)", (login, role)).lastrowid
        except sqlite3.IntegrityError:
            raise Problem(409, "Этот ник уже занят. Войдите по паролю или привяжите выданный ключ.") from None
        account = {"id": key_id, "name": login, "role": role}
    save_credentials(db, account["id"], login, salt, verifier)
    if key:
        db.execute("UPDATE accounts SET token_hash=NULL WHERE id=?", (account["id"],))
    record(db, account["id"], "account.password_registered", account["id"])
    return issue_session(db, account["id"]) | {"first_registration": first_registration}


def password_auth(path, data, enrolling):
    login, password = password_data(data, enrolling)
    key = data.get("key", "")
    if enrolling:
        if not isinstance(key, str) or (key and not ACCESS_TOKEN.fullmatch(key)):
            bad("Проверьте ключ, выданный владельцем.")
        registration_type = data.get("registration_type", "buyer")
        if registration_type not in ("buyer", "director"):
            bad("Выберите регистрацию покупателя или директора.")
        salt = secrets.token_bytes(16)
        verifier = password_verifier(password, salt)
        with database(path, True) as db:
            return enroll(db, login, salt, verifier, key, registration_type)
    with database(path) as db:
        stored = db.execute("SELECT a.id,a.name,a.role,c.salt,c.verifier FROM credentials c "
                            "JOIN accounts a ON a.id=c.account WHERE c.login=? AND c.verifier IS NOT NULL",
                            (login,)).fetchone()
    salt = stored["salt"] if stored is not None else bytes(16)
    expected = stored["verifier"] if stored is not None else bytes(32)
    valid = secrets.compare_digest(password_verifier(password, salt), expected)
    if stored is None or not valid:
        raise Problem(401, "Неверный ник или пароль.")
    with database(path, True) as db:
        current = db.execute("SELECT a.id,a.name,a.role FROM credentials c JOIN accounts a ON a.id=c.account "
                             "WHERE c.account=? AND c.salt=? AND c.verifier=?",
                             (stored["id"], salt, expected)).fetchone()
        if current is None:
            raise Problem(401, "Пароль изменился. Войдите снова.")
        return issue_session(db, current["id"])


def bearer_token(header):
    prefix, _, token = header.partition(" ")
    if prefix != "Bearer" or not ACCESS_TOKEN.fullmatch(token):
        raise Problem(401, "Войдите в контору.")
    return token_hash(token)


def authenticate(db, header):
    digest = bearer_token(header)
    account = db.execute(ACCOUNT_PROFILE + " JOIN sessions s ON a.id=s.account WHERE s.token_hash=? AND s.expires>?",
                         (digest, int(time()))).fetchone()
    if account is None:
        account = db.execute(ACCOUNT_PROFILE + " WHERE a.token_hash=?", (digest,)).fetchone()
    if account is None:
        raise Problem(401, "Сеанс завершён или доступ отозван. Войдите снова.")
    return dict(account)


def product_rows(db, active_only, organization):
    clause = " AND p.active=1" if active_only else ""
    result = []
    for row in db.execute(PRODUCTS + " WHERE p.organization=?" + clause + " ORDER BY p.name COLLATE NOCASE, p.id",
                          (organization,)):
        product = dict(row)
        product["components"] = json.loads(product["components"])
        result.append(product)
    return result


COMPANY_QUERY = """
SELECT o.id,o.name,coalesce(c.login,o.owner_nickname) AS owner,
       coalesce(r.count,0) AS review_count,coalesce(r.rating,0) AS rating
FROM organizations o
LEFT JOIN credentials c ON c.account=o.owner
LEFT JOIN (SELECT organization,count(*) AS count,avg(rating) AS rating FROM organization_reviews GROUP BY organization) r
    ON r.organization=o.id
"""


def organization_reviews(db, organization):
    company = require_row(db.execute(COMPANY_QUERY + " WHERE o.id=?", (organization,)).fetchone(),
                          "Организация не найдена.")
    reviews = [dict(row) for row in db.execute("""
        SELECT r.id,r.rating,r.comment,r.created,coalesce(c.login,a.name) AS author
        FROM organization_reviews r JOIN accounts a ON a.id=r.author LEFT JOIN credentials c ON c.account=a.id
        WHERE r.organization=? ORDER BY r.id DESC LIMIT 100
        """, (organization,))]
    return {"organization": dict(company), "reviews": reviews}


def create_review(db, account, data):
    source = string(data, "source", 16)
    key = integer(data, "id", 1, 2**31 - 1)
    rating = integer(data, "rating", 1, 5)
    comment = string(data, "comment", 240, False)
    if source == "order":
        deal = db.execute("SELECT organization,status AS state FROM orders WHERE id=? AND customer=?",
                          (key, account["id"])).fetchone()
        done, order, delivery = "completed", key, None
    elif source == "delivery":
        deal = db.execute("""
            SELECT d.organization,d.status AS state FROM purchase_deliveries d
            JOIN purchase_requests p ON p.id=d.purchase WHERE d.id=? AND p.buyer=?
            """, (key, account["id"])).fetchone()
        done, order, delivery = "received", None, key
    else:
        bad("Выберите завершённую сделку.")
    if deal is None:
        raise Problem(404, "Сделка не найдена.")
    if deal["state"] != done:
        raise Problem(409, "Отзыв можно оставить после завершения сделки.")
    if deal["organization"] == account["organization"]:
        raise Problem(403, "Оценивать свою контору нельзя.")
    review = db.execute("""
        INSERT INTO organization_reviews(organization,author,order_id,delivery_id,rating,comment,created)
        VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING RETURNING id
        """, (deal["organization"], account["id"], order, delivery, rating, comment, now())).fetchone()
    if review is None:
        previous = db.execute("SELECT id,rating,comment FROM organization_reviews WHERE order_id=? OR delivery_id=?",
                              (order, delivery)).fetchone()
        if previous["rating"] == rating and previous["comment"] == comment:
            return {"id": previous["id"]}
        raise Problem(409, "По этой сделке уже оставлен отзыв.")
    record(db, account["id"], "organization.review", review["id"])
    return {"id": review["id"]}


def create_organization(db, account, data):
    permit(account, ("owner",))
    if account["organization"] is not None:
        raise Problem(409, "У этой учётной записи уже есть организация.")
    name = string(data, "name", 64)
    try:
        key = db.execute("INSERT INTO organizations(name,name_key,owner,owner_nickname) "
                         "VALUES (?,?,?,(SELECT login FROM credentials WHERE account=?))",
                         (name, name.casefold(), account["id"], account["id"])).lastrowid
    except sqlite3.IntegrityError:
        raise Problem(409, "Название организации уже используется.") from None
    db.execute("UPDATE accounts SET organization=? WHERE id=?", (key, account["id"]))
    record(db, account["id"], "organization.create", key)
    return dict(db.execute(COMPANY_QUERY + " WHERE o.id=?", (key,)).fetchone())


def staff_organization(account, roles=EMPLOYEES):
    permit(account, roles)
    if account["organization"] is None:
        raise Problem(403, "Сначала создайте организацию или получите доступ к ней.")
    return account["organization"]


def seed_catalog(path, organization=None):
    with (ROOT / "building_catalog_26_3.json").open(encoding="utf-8") as file:
        catalog = json.load(file)
    initialize(path)
    with database(path, True) as db:
        if organization is None:
            companies = db.execute("SELECT id FROM organizations ORDER BY id LIMIT 2").fetchall()
            if len(companies) != 1:
                raise Problem(400, "Укажите организацию для исходного каталога через --organization.")
            organization = companies[0]["id"]
        require_row(db.execute("SELECT id FROM organizations WHERE id=?", (organization,)).fetchone(),
                    "Организация не найдена.")
        added = 0
        for entry in catalog["products"]:
            product = catalog_product(entry | {"active": True, "price": 0, "unit_sale": False})
            change = db.execute(
                "INSERT INTO products(item,components,name,description,price,active,category,stack_size,stack_price,"
                "shulker_price,unit_sale,organization) VALUES (?,?,?,?,?,?,?,?,?,?,?,?) "
                "ON CONFLICT(organization,item,components) DO NOTHING", (*product, organization))
            added += change.rowcount
        record(db, None, "catalog.seed", catalog["minecraft"])
    return added, len(catalog["products"])


def order_subtotal(product, quantity):
    stack_size = product["stack_size"]
    stack_price, shulker_price = product["stack_price"], product["shulker_price"]
    unit_price = product["price"] if product["unit_sale"] else None
    if stack_price is None and shulker_price is None and unit_price is None:
        raise Problem(409, f"Цена пока уточняется: {product['name']}.")
    if unit_price is not None:
        stack_price = min(stack_price, unit_price * stack_size) if stack_price is not None else unit_price * stack_size
    if shulker_price is not None and stack_price is not None:
        shulker_price = min(shulker_price, 27 * stack_price)
    total = 0
    for package, price in ((27 * stack_size, shulker_price), (stack_size, stack_price), (1, unit_price)):
        if price is not None:
            count, quantity = divmod(quantity, package)
            total += count * price
    if quantity:
        raise Problem(409, f"Выберите доступный размер партии: {product['name']}.")
    return total


def orders(db, account):
    organization = account["organization"] if account["role"] in EMPLOYEES else None
    result = [dict(row) for row in db.execute(
        "SELECT o.*,a.name AS buyer,s.name AS organization_name,(r.id IS NOT NULL) AS reviewed FROM orders o "
        "JOIN accounts a ON a.id=o.customer JOIN organizations s ON s.id=o.organization "
        "LEFT JOIN organization_reviews r ON r.order_id=o.id "
        "WHERE o.customer=? OR o.organization=? ORDER BY o.id DESC LIMIT 200", (account["id"], organization))]
    for row in result:
        row["managed"] = row["organization"] == organization
        row["mine"] = row["customer"] == account["id"]
        row["can_review"] = (row["mine"] and row["status"] == "completed" and not row["reviewed"]
                             and row["organization"] != account["organization"])
        row["lines"] = [dict(line) for line in db.execute(
            "SELECT name,quantity,price,coalesce(line_total,quantity*price) AS line_total "
            "FROM order_lines WHERE order_id=? ORDER BY product", (row["id"],))]
        if row["managed"] and row["status"] in ("new", "processing"):
            row["allocations"] = [dict(pick) for pick in db.execute(
                "SELECT l.name AS product_name,a.quantity,c.name AS container_name,w.name AS warehouse_name,"
                "c.server,c.dimension,c.x,c.y,c.z FROM allocations a "
                "JOIN order_lines l ON l.order_id=a.order_id AND l.product=a.product "
                "JOIN containers c ON c.id=a.container JOIN warehouses w ON w.id=c.warehouse "
                "WHERE a.order_id=? ORDER BY w.name,c.name,l.name", (row["id"],))]
    return result


def trade_statistics(db):
    players = [dict(row) for row in db.execute("""
        WITH deals(buyer,seller,amount) AS (
            SELECT o.customer,org.owner,o.total
            FROM orders o JOIN organizations org ON org.id=o.organization
            WHERE o.status='completed' AND o.customer<>org.owner
            UNION ALL
            SELECT p.buyer,d.seller,p.price*d.quantity
            FROM purchase_deliveries d JOIN purchase_requests p ON p.id=d.purchase
            WHERE d.status='received' AND p.buyer<>d.seller
        ), entries(player,sold,bought,earned) AS (
            SELECT seller,1,0,amount FROM deals
            UNION ALL
            SELECT buyer,0,1,0 FROM deals
        )
        SELECT coalesce(c.login,org.owner_nickname,a.name) AS name,
               sum(e.sold) AS sold,sum(e.bought) AS bought,sum(e.earned) AS earned
        FROM entries e JOIN accounts a ON a.id=e.player
        LEFT JOIN credentials c ON c.account=a.id
        LEFT JOIN organizations org ON org.owner=a.id
        GROUP BY a.id ORDER BY earned DESC,sold DESC,bought DESC,name COLLATE NOCASE,a.id
        """)]
    return {"deal_count": sum(row["sold"] for row in players),
            "turnover": sum(row["earned"] for row in players), "players": players}


def record_catalog_visit(db, account, data):
    organization = integer(data, "organization", 1, 2**31 - 1)
    company = require_row(db.execute("SELECT owner FROM organizations WHERE id=?", (organization,)).fetchone(),
                          "Организация не найдена.")
    viewer = account["id"]
    if viewer == company["owner"] or account["organization"] == organization:
        return {"counted": False}
    viewed = int(time())
    inserted = db.execute("""
        INSERT INTO catalog_visits(organization,viewer,viewed)
        SELECT ?,?,? WHERE NOT EXISTS (
            SELECT 1 FROM catalog_visits WHERE organization=? AND viewer=? AND viewed>?
        )
        """, (organization, viewer, viewed, organization, viewer, viewed - 30 * 60)).rowcount
    return {"counted": bool(inserted)}


def company_analytics(db, organization, days, today):
    start = today - timedelta(days=days - 1)
    window = (start.isoformat(), today.isoformat())
    series = {(start + timedelta(days=i)).isoformat(): {"deals": 0, "revenue": 0, "visits": 0} for i in range(days)}
    sales = db.execute("""
        WITH deals(day,revenue) AS (
            SELECT date(o.updated,'localtime'),o.total FROM orders o JOIN organizations org ON org.id=o.organization
            WHERE o.organization=? AND o.status='completed' AND o.customer<>org.owner
            UNION ALL
            SELECT date(d.received_at,'localtime'),p.price*d.quantity FROM purchase_deliveries d
            JOIN purchase_requests p ON p.id=d.purchase
            WHERE d.organization=? AND d.status='received'
        )
        SELECT day,count(*) AS deals,sum(revenue) AS revenue FROM deals WHERE day BETWEEN ? AND ? GROUP BY day
        """, (organization, organization, *window))
    for row in sales:
        series[row["day"]].update(deals=row["deals"], revenue=row["revenue"])
    views = db.execute("""
        WITH visits AS (
            SELECT date(viewed,'unixepoch','localtime') AS day,viewer FROM catalog_visits WHERE organization=?
        ), period AS (SELECT * FROM visits WHERE day BETWEEN ? AND ?)
        SELECT day,count(*) AS visits FROM period GROUP BY day
        UNION ALL SELECT NULL,count(DISTINCT viewer) FROM period
        """, (organization, *window))
    visitors = 0
    for row in views:
        if row["day"] is None:
            visitors = row["visits"]
        else:
            series[row["day"]]["visits"] = row["visits"]
    return {"series": [{"date": day, **metrics} for day, metrics in series.items()],
            "deals": sum(v["deals"] for v in series.values()), "revenue": sum(v["revenue"] for v in series.values()),
            "visits": sum(v["visits"] for v in series.values()), "visitors": visitors}


def request_key(data):
    request = string(data, "request", 36)
    try:
        uuid.UUID(request)
    except ValueError:
        bad("Неверный идентификатор заявки.")
    return request


def create_order(db, account, data):
    request = request_key(data)
    prior = db.execute("SELECT id,status,total FROM orders WHERE customer=? AND request=?",
                       (account["id"], request)).fetchone()
    if prior:
        return dict(prior)
    lines = data.get("lines")
    if not isinstance(lines, list) or not 1 <= len(lines) <= 64:
        bad("Добавьте от 1 до 64 позиций.")
    wanted = {}
    for line in lines:
        if not isinstance(line, dict):
            bad("Неверная позиция заказа.")
        product_id = integer(line, "product", 1, 2**31 - 1)
        if product_id in wanted:
            bad("Позиции заказа должны быть уникальны.")
        wanted[product_id] = integer(line, "quantity", 1, 100_000)
    matched = db.execute("SELECT organization FROM products WHERE id=? AND active=1", (next(iter(wanted)),)).fetchone()
    if matched is None:
        raise Problem(409, "Товар больше не доступен.")
    organization = matched["organization"]
    if "organization" in data and integer(data, "organization", 1, 2**31 - 1) != organization:
        raise Problem(409, "Товары в заказе должны быть из одной организации.")
    catalog = {row["id"]: row for row in product_rows(db, True, organization)}
    details = []
    total = 0
    for product_id, quantity in wanted.items():
        product = catalog.get(product_id)
        if product is None or product["available"] < quantity:
            name = product["name"] if product is not None else f"№{product_id}"
            raise Problem(409, f"Недостаточно в наличии: {name}.")
        subtotal = order_subtotal(product, quantity)
        details.append((product_id, product["name"], quantity, product["price"], subtotal))
        total += subtotal
    stamp = now()
    order_id = db.execute("INSERT INTO orders(customer,request,status,created,updated,total,organization) "
                          "VALUES (?,?,?,?,?,?,?)", (account["id"], request, "new", stamp, stamp, total, organization)).lastrowid
    db.executemany("INSERT INTO order_lines(order_id,product,name,quantity,price,line_total) VALUES (?,?,?,?,?,?)",
                   [(order_id, *line) for line in details])
    for product, _, quantity, _, _ in details:
        remaining = quantity
        bins = db.execute("SELECT b.container,b.available FROM product_bins b JOIN containers c ON c.id=b.container "
                          "WHERE b.product=? AND b.available>0 ORDER BY c.warehouse,c.id", (product,)).fetchall()
        for storage in bins:
            take = min(remaining, storage["available"])
            db.execute("INSERT INTO allocations(order_id,product,container,quantity) VALUES (?,?,?,?)",
                       (order_id, product, storage["container"], take))
            remaining -= take
            if not remaining:
                break
    record(db, account["id"], "order.create", order_id)
    return {"id": order_id, "status": "new", "total": total}


PURCHASE_QUERY = """
SELECT p.id,p.buyer AS buyer_id,p.item,p.components,p.name,p.note,p.price,p.target,p.status,p.created,
       coalesce(c.login,a.name) AS buyer,c.login AS buyer_login,
       coalesce((SELECT sum(d.quantity) FROM purchase_deliveries d WHERE d.purchase=p.id AND d.status='received'),0) AS received,
       coalesce((SELECT sum(d.quantity) FROM purchase_deliveries d WHERE d.purchase=p.id AND d.status='pending'),0) AS pending
FROM purchase_requests p JOIN accounts a ON a.id=p.buyer LEFT JOIN credentials c ON c.account=a.id
"""


def purchase_view(row, account):
    mine = row["buyer_id"] == account["id"]
    result = dict(row) | {"mine": mine, "components": json.loads(row["components"])}
    result.pop("buyer_id")
    result["can_supply"] = (not mine and row["status"] == "open" and account["role"] in EMPLOYEES
                            and account["organization"] is not None
                            and (row["target"] is None or row["received"] + row["pending"] < row["target"]))
    return result


def purchase_board(db, account, mine):
    organization = account["organization"] if account["role"] in EMPLOYEES else None
    rows = db.execute(PURCHASE_QUERY + """
        WHERE p.buyer=? OR (NOT ? AND (p.status='open' OR EXISTS (
            SELECT 1 FROM purchase_deliveries d WHERE d.purchase=p.id AND d.organization=?)))
        ORDER BY p.id DESC LIMIT 200
        """, (account["id"], mine, organization))
    return {"purchases": [purchase_view(row, account) for row in rows]}


def purchase_detail(db, account, key):
    organization = account["organization"] if account["role"] in EMPLOYEES else None
    row = require_row(db.execute(PURCHASE_QUERY + """
        WHERE p.id=? AND (p.status='open' OR p.buyer=? OR EXISTS (
            SELECT 1 FROM purchase_deliveries d WHERE d.purchase=p.id AND d.organization=?))
        """, (key, account["id"], organization)).fetchone(), "Предложение не найдено.")
    result = purchase_view(row, account)
    result["deliveries"] = [dict(batch) | {"can_cancel": bool(batch["can_cancel"]), "can_review": bool(batch["can_review"])}
                            for batch in db.execute("""
        SELECT d.id,d.quantity,d.status,d.created,o.name AS organization,coalesce(c.login,a.name) AS seller,
               (d.seller=? OR (?='owner' AND d.organization=?)) AS can_cancel,
               (r.id IS NOT NULL) AS reviewed,
               (? AND d.status='received' AND d.organization IS NOT ? AND r.id IS NULL) AS can_review
        FROM purchase_deliveries d JOIN organizations o ON o.id=d.organization
        JOIN accounts a ON a.id=d.seller LEFT JOIN credentials c ON c.account=a.id
        LEFT JOIN organization_reviews r ON r.delivery_id=d.id
        WHERE d.purchase=? AND (? OR d.organization=?)
        ORDER BY (d.status='pending') DESC,d.id DESC LIMIT 200
        """, (account["id"], account["role"], organization, result["mine"], account["organization"],
              key, result["mine"], organization))]
    return result


def create_purchase(db, account, data):
    request = request_key(data)
    previous = db.execute("SELECT id FROM purchase_requests WHERE buyer=? AND request=?", (account["id"], request)).fetchone()
    if previous:
        return dict(previous)
    mode = string(data, "mode", 16)
    if mode not in ("fixed", "standing"):
        bad("Выберите разовую или постоянную покупку.")
    target = integer(data, "quantity", 1, 100_000) if mode == "fixed" else None
    key = db.execute("""
        INSERT INTO purchase_requests(buyer,request,item,components,name,note,price,target,status,created)
        VALUES (?,?,?,?,?,?,?,?,'open',?)
        """, (account["id"], request, identifier(data, "item"), canonical_components(data), string(data, "name", 80),
              string(data, "note", 160, False), integer(data, "price", 1, PRICE_LIMIT), target, now())).lastrowid
    record(db, account["id"], "purchase.create", key)
    return {"id": key}


def supply_purchase(db, account, data):
    organization = staff_organization(account)
    request = request_key(data)
    previous = db.execute("SELECT id FROM purchase_deliveries WHERE seller=? AND request=?",
                          (account["id"], request)).fetchone()
    if previous:
        return dict(previous)
    key = integer(data, "id", 1, 2**31 - 1)
    quantity = integer(data, "quantity", 1, 100_000)
    row = require_row(db.execute(PURCHASE_QUERY + " WHERE p.id=?", (key,)).fetchone(), "Предложение не найдено.")
    if row["buyer_id"] == account["id"]:
        raise Problem(403, "Нельзя предложить поставку самому себе.")
    if row["status"] != "open":
        raise Problem(409, "Предложение уже закрыто.")
    if row["target"] is not None and quantity > row["target"] - row["received"] - row["pending"]:
        raise Problem(409, "Столько предметов уже не требуется. Обновите предложение и проверьте остаток.")
    batch = db.execute("""
        INSERT INTO purchase_deliveries(purchase,seller,organization,request,quantity,status,created)
        VALUES (?,?,?,?,?,'pending',?)
        """, (key, account["id"], organization, request, quantity, now())).lastrowid
    record(db, account["id"], "purchase.supply", batch)
    return {"id": batch}


def change_purchase(db, account, data):
    key = integer(data, "id", 1, 2**31 - 1)
    action = string(data, "action", 16)
    row = require_row(db.execute("SELECT buyer,target,status FROM purchase_requests WHERE id=?", (key,)).fetchone(),
                      "Предложение не найдено.")
    if action == "close":
        if row["buyer"] != account["id"]:
            raise Problem(403, "Закрыть предложение может только покупатель.")
        if row["status"] == "open":
            db.execute("UPDATE purchase_requests SET status='closed' WHERE id=?", (key,))
            db.execute("UPDATE purchase_deliveries SET status='cancelled' WHERE purchase=? AND status='pending'", (key,))
            record(db, account["id"], "purchase.close", key)
        return {"id": key}
    if action not in ("received", "declined", "cancelled"):
        bad("Выберите действие для поставки.")
    batch = integer(data, "delivery", 1, 2**31 - 1)
    delivery = require_row(db.execute("SELECT seller,organization,status FROM purchase_deliveries WHERE id=? AND purchase=?",
                                      (batch, key)).fetchone(), "Поставка не найдена.")
    supplier = (delivery["seller"] == account["id"]
                or (account["role"] == "owner" and account["organization"] == delivery["organization"]))
    if not (supplier if action == "cancelled" else row["buyer"] == account["id"]):
        raise Problem(403, "У вашей учётной записи нет доступа к этой поставке.")
    if delivery["status"] == action:
        return {"id": key}
    if row["status"] != "open" or delivery["status"] != "pending":
        raise Problem(409, "Эта поставка уже обработана.")
    db.execute("UPDATE purchase_deliveries SET status=?,received_at=? WHERE id=?",
               (action, now() if action == "received" else None, batch))
    if action == "received" and row["target"] is not None:
        received = db.execute("SELECT sum(quantity) FROM purchase_deliveries WHERE purchase=? AND status='received'",
                              (key,)).fetchone()[0]
        if received == row["target"]:
            db.execute("UPDATE purchase_requests SET status='filled' WHERE id=?", (key,))
    record(db, account["id"], "purchase." + action, batch)
    return {"id": key}


def verify_pick(db, order_id, starting):
    rows = db.execute(
        "SELECT a.*,c.revision,c.name,coalesce(b.quantity,0) AS current_quantity FROM allocations a "
        "JOIN containers c ON c.id=a.container LEFT JOIN product_bins b ON b.product=a.product AND b.container=a.container "
        "WHERE a.order_id=?", (order_id,)).fetchall()
    if not rows:
        raise Problem(409, "У этого заказа отсутствует складское распределение.")
    for row in rows:
        if starting:
            occupied = db.execute(
                "SELECT 1 FROM allocations a JOIN orders o ON o.id=a.order_id "
                "WHERE a.product=? AND a.container=? AND o.status='processing' LIMIT 1",
                (row["product"], row["container"])).fetchone()
            if occupied:
                raise Problem(409, f"Та же позиция в контейнере «{row['name']}» уже собирается для другого заказа.")
            if row["current_quantity"] < row["quantity"]:
                raise Problem(409, f"В контейнере «{row['name']}» недостаточно товара для выдачи.")
            db.execute("UPDATE allocations SET before_quantity=?,before_revision=? "
                       "WHERE order_id=? AND product=? AND container=?",
                       (row["current_quantity"], row["revision"], order_id, row["product"], row["container"]))
        elif (row["before_revision"] is None or row["revision"] <= row["before_revision"]
              or row["current_quantity"] > row["before_quantity"] - row["quantity"]):
            raise Problem(409, f"Снимок «{row['name']}» ещё не подтверждает выдачу. Проверьте и откройте контейнер заново.")


def change_order(db, account, data):
    order_id = integer(data, "id", 1, 2**31 - 1)
    action = string(data, "action", 16)
    order = require_row(db.execute("SELECT * FROM orders WHERE id=?", (order_id,)).fetchone(), "Заказ не найден.")
    old = order["status"]
    manages = (account["role"] in EMPLOYEES and account["organization"] is not None
               and order["organization"] == account["organization"])
    if not manages and order["customer"] != account["id"]:
        raise Problem(404, "Заказ не найден.")
    if action == "cancelled" and old == "new":
        pass
    else:
        if not manages:
            raise Problem(403, "Управлять заказом могут сотрудники организации, которая его приняла.")
        if (old, action) not in {("new", "processing"), ("processing", "completed"), ("processing", "cancelled")}:
            raise Problem(409, "Действие недоступно для текущего состояния заказа.")
    if action in ("processing", "completed"):
        verify_pick(db, order_id, action == "processing")
    db.execute("UPDATE orders SET status=?,updated=? WHERE id=?", (action, now(), order_id))
    record(db, account["id"], "order." + action, order_id)
    return {"id": order_id, "status": action}


CONTAINER_QUERY = """
SELECT c.*, w.name AS warehouse_name, w.owner AS warehouse_owner, owner.name AS warehouse_owner_name,
       w.organization,
       a.name AS employee FROM containers c
JOIN warehouses w ON w.id=c.warehouse JOIN accounts a ON a.id=c.responsible
LEFT JOIN accounts owner ON owner.id=w.owner
"""


def warehouse_rows(db, organization):
    return [dict(row) for row in db.execute(
        "SELECT w.*,a.name AS owner_name FROM warehouses w LEFT JOIN accounts a ON a.id=w.owner "
        "WHERE w.organization=? ORDER BY w.name", (organization,))]


def warehouse_view(db, organization):
    return {
        "warehouses": warehouse_rows(db, organization),
        "containers": [dict(row) for row in db.execute(
            CONTAINER_QUERY + " WHERE w.organization=? ORDER BY w.name,c.name,c.id", (organization,))],
        "inventory": [dict(row) | {"components": json.loads(row["components"])} for row in db.execute(
            "SELECT i.*,c.name AS container_name,w.name AS warehouse_name,p.id AS product,p.name AS product_name "
            "FROM inventory i JOIN containers c ON c.id=i.container JOIN warehouses w ON w.id=c.warehouse "
            "LEFT JOIN products p ON p.item=i.item AND p.components=i.components AND p.organization=w.organization "
            "WHERE w.organization=? ORDER BY w.name,c.name,i.item,i.components", (organization,))],
    }


def find_container(db, coordinates):
    row = db.execute(CONTAINER_QUERY + " WHERE c.server=? AND c.dimension=? AND c.x=? AND c.y=? AND c.z=?",
                     coordinates).fetchone()
    return dict(row) if row else None


def register(db, account, data):
    organization = staff_organization(account)
    coordinates = location(data)
    kind = string(data, "kind", 32)
    if kind not in CONTAINERS:
        bad("Этот тип контейнера не поддерживается.")
    name = string(data, "name", 80)
    warehouse = integer(data, "warehouse", 1, 2**31 - 1)
    require_row(db.execute("SELECT id FROM warehouses WHERE id=? AND organization=?", (warehouse, organization)).fetchone(),
                "Склад не найден.")
    if find_container(db, coordinates):
        raise Problem(409, "Контейнер по этому адресу уже зарегистрирован.")
    key = str(uuid.uuid4())
    db.execute("INSERT INTO containers(id,server,dimension,x,y,z,kind,name,warehouse,created,responsible) "
               "VALUES (?,?,?,?,?,?,?,?,?,?,?)", (key, *coordinates, kind, name, warehouse, now(), account["id"]))
    record(db, account["id"], "container.register", key)
    container = find_container(db, coordinates)
    return container | {"can_scan": container["warehouse_owner"] == account["id"]}


def scan(db, account, data):
    organization = staff_organization(account)
    key = string(data, "id", 36)
    revision = integer(data, "revision", 0, 2**53 - 1)
    container = require_row(db.execute(CONTAINER_QUERY + " WHERE c.id=? AND w.organization=?", (key, organization)).fetchone(),
                            "Контейнер отсутствует в ведомости.")
    if container["warehouse_owner"] != account["id"]:
        raise Problem(403, "Обновить содержимое может только владелец этого склада.")
    if location(data) != tuple(container[col] for col in ("server", "dimension", "x", "y", "z")):
        raise Problem(409, "Адрес сканирования не совпадает с зарегистрированным.")
    if string(data, "kind", 32) != container["kind"]:
        raise Problem(409, "Тип контейнера изменился. Проверьте регистрацию.")
    if revision != container["revision"]:
        raise Problem(409, "Ведомость уже обновлена. Откройте контейнер заново.")
    count = 54 if container["kind"].startswith("double_") else 27
    slots = data.get("slots")
    if not isinstance(slots, list) or len(slots) != count:
        bad("Нужен полный снимок ячеек контейнера.")
    totals = {}
    for slot in slots:
        if slot is None:
            continue
        if not isinstance(slot, dict):
            bad("Неверное содержимое ячейки.")
        stack = integer(slot, "maxStack", 1, 99)
        quantity = integer(slot, "quantity", 1, 127)
        sku = (identifier(slot, "item"), canonical_components(slot))
        name = string(slot, "displayName", 80, False)
        existing, maximum, previous_name = totals.get(sku, (0, stack, ""))
        if maximum != stack:
            bad("Размер стака предмета не совпадает в разных ячейках.")
        totals[sku] = (existing + quantity, stack, name or previous_name)
    db.execute("DELETE FROM inventory WHERE container=?", (key,))
    db.executemany("INSERT INTO inventory(container,item,components,quantity,max_stack,display_name) VALUES (?,?,?,?,?,?)",
                   [(key, *sku, *value) for sku, value in totals.items()])
    stamp = now()
    db.execute("UPDATE containers SET scanned=?,revision=revision+1 WHERE id=?", (stamp, key))
    record(db, account["id"], "container.scan", key)
    return {"scanned": stamp, "revision": revision + 1}


def catalog_product(data, previous=None):
    item = identifier(data, "item")
    components = canonical_components(data)
    name = string(data, "name", 80)
    description = string(data, "description", 240, False)
    price = integer(data, "price", 0, PRICE_LIMIT)
    active = data.get("active")
    if type(active) is not bool:
        bad("Укажите видимость товара.")
    fields = {"category": "special", "stack_size": 64, "unit_sale": True, "stack_price": None, "shulker_price": None}
    if previous is not None:
        fields.update({key: previous[key] for key in fields})
        fields["unit_sale"] = bool(fields["unit_sale"])
    fields.update({key: data[key] for key in fields if key in data})
    if fields["category"] not in CATEGORIES or type(fields["unit_sale"]) is not bool:
        bad("Проверьте категорию и настройку поштучной продажи.")
    stack_size = integer(fields, "stack_size", 1, 99)
    prices = [None if fields[key] in (None, "") else integer(fields, key, 0, PRICE_LIMIT)
              for key in ("stack_price", "shulker_price")]
    return (item, components, name, description, price, active, fields["category"], stack_size, *prices,
            fields["unit_sale"])


def update_product(db, data, organization):
    old = db.execute("SELECT * FROM products WHERE organization=? AND item=? AND components=?",
                     (organization, identifier(data, "item"), canonical_components(data))).fetchone()
    values = catalog_product(data, old)
    row = db.execute("INSERT INTO products(item,components,name,description,price,active,category,stack_size,stack_price,"
                     "shulker_price,unit_sale,organization) VALUES (?,?,?,?,?,?,?,?,?,?,?,?) "
                     "ON CONFLICT(organization,item,components) DO UPDATE SET name=excluded.name,description=excluded.description,"
                     "price=excluded.price,active=excluded.active,category=excluded.category,"
                     "stack_size=excluded.stack_size,stack_price=excluded.stack_price,shulker_price=excluded.shulker_price,"
                     "unit_sale=excluded.unit_sale RETURNING id", (*values, organization)).fetchone()
    return dict(row)


def warehouse_owner(db, data, organization, default=None):
    if "owner" not in data and default is not None:
        return default
    key = integer(data, "owner", 1, 2**31 - 1)
    owner = require_row(db.execute("SELECT id,role FROM accounts WHERE id=? AND organization=?", (key, organization)).fetchone(),
                        "Учётная запись владельца не найдена.")
    permit(owner, EMPLOYEES)
    return key


GET_ROUTES = {"/v1/me", "/v1/catalog", "/v1/organizations", "/v1/reviews", "/v1/orders", "/v1/purchases", "/v1/statistics", "/v1/warehouse",
              "/v1/warehouse/registry", "/v1/admin", "/v1/admin/analytics"}
SYNC_ROUTES = {"/v1/catalog", "/v1/organizations", "/v1/reviews", "/v1/orders", "/v1/purchases", "/v1/statistics", "/v1/warehouse", "/v1/admin",
               "/v1/admin/analytics"}
PUBLIC_AUTH = {"/v1/auth/login", "/v1/auth/register"}
POST_ROUTES = {
    "/v1/orders", "/v1/orders/action", "/v1/warehouse/register", "/v1/warehouse/scan",
    "/v1/admin/warehouse", "/v1/admin/warehouse/owner", "/v1/admin/account", "/v1/admin/token", "/v1/admin/product",
    "/v1/auth/logout", "/v1/account/role", "/v1/organizations", "/v1/reviews", "/v1/catalog/visit",
    "/v1/purchases", "/v1/purchases/supply", "/v1/purchases/action",
} | PUBLIC_AUTH


def dispatch(db, account, method, path, data):
    if method == "GET":
        if path == "/v1/me":
            return account
        if path == "/v1/admin/analytics":
            return company_analytics(db, staff_organization(account, ("owner",)), data.get("days", 7), data.get("today", date.today()))
        if path == "/v1/organizations":
            return {"organizations": [dict(row) for row in db.execute(COMPANY_QUERY + " ORDER BY o.name_key,o.id")]}
        if path == "/v1/reviews":
            return organization_reviews(db, integer(data, "organization", 1, 2**31 - 1))
        if path == "/v1/catalog":
            selected = data.get("organization", account["organization"])
            if selected is None:
                company = db.execute(COMPANY_QUERY + " ORDER BY o.id LIMIT 1").fetchone()
            else:
                company = require_row(db.execute(COMPANY_QUERY + " WHERE o.id=?", (selected,)).fetchone(),
                                      "Организация не найдена.")
            if company is None:
                return {"organization": None, "products": []}
            return {"organization": dict(company), "products": product_rows(db, True, company["id"])}
        if path == "/v1/orders":
            return {"orders": orders(db, account)}
        if path == "/v1/statistics":
            return trade_statistics(db)
        if path == "/v1/purchases":
            if "id" in data:
                return purchase_detail(db, account, data["id"])
            return purchase_board(db, account, data.get("mine", False))
        if path == "/v1/warehouse":
            return warehouse_view(db, staff_organization(account))
        if path == "/v1/warehouse/registry":
            organization = staff_organization(account)
            return {"containers": [dict(row) | {"can_scan": row["warehouse_owner"] == account["id"]}
                                   for row in db.execute(
                "SELECT c.id,c.server,c.dimension,c.x,c.y,c.z,c.kind,c.revision,w.owner AS warehouse_owner "
                "FROM containers c JOIN warehouses w ON w.id=c.warehouse WHERE w.organization=?", (organization,))]}
        organization = staff_organization(account, ("owner",))
        return {
            "products": product_rows(db, False, organization),
            "accounts": [dict(row) for row in db.execute(
                "SELECT a.id,a.name,a.role,c.login,(a.token_hash IS NOT NULL OR c.verifier IS NOT NULL) AS enabled "
                "FROM accounts a LEFT JOIN credentials c ON c.account=a.id WHERE a.organization=? ORDER BY a.id",
                (organization,))],
            "warehouses": warehouse_rows(db, organization),
        }
    if path == "/v1/organizations":
        return create_organization(db, account, data)
    if path == "/v1/account/role":
        return switch_role(db, account, data)
    if path == "/v1/catalog/visit":
        return record_catalog_visit(db, account, data)
    if path == "/v1/reviews":
        return create_review(db, account, data)
    if path == "/v1/orders":
        return create_order(db, account, data)
    if path == "/v1/orders/action":
        return change_order(db, account, data)
    if path == "/v1/purchases":
        return create_purchase(db, account, data)
    if path == "/v1/purchases/supply":
        return supply_purchase(db, account, data)
    if path == "/v1/purchases/action":
        return change_purchase(db, account, data)
    if path.startswith("/v1/warehouse/"):
        if path.endswith("/register"):
            return register(db, account, data)
        return scan(db, account, data)
    organization = staff_organization(account, ("owner",))
    if path.endswith("/warehouse"):
        owner = warehouse_owner(db, data, organization, account["id"])
        try:
            key = db.execute("INSERT INTO warehouses(name,owner,organization) VALUES (?,?,?)",
                             (string(data, "name", 80), owner, organization)).lastrowid
        except sqlite3.IntegrityError:
            raise Problem(409, "Склад с этим названием уже существует.") from None
        result = {"id": key}
    elif path.endswith("/warehouse/owner"):
        key = integer(data, "id", 1, 2**31 - 1)
        owner = warehouse_owner(db, data, organization)
        require_row(db.execute("UPDATE warehouses SET owner=? WHERE id=? AND organization=? RETURNING id",
                               (owner, key, organization)).fetchone(),
                    "Склад не найден.")
        result = {"id": key, "owner": owner}
    elif path.endswith("/account"):
        role = string(data, "role", 16)
        if role not in ("customer", "warehouse"):
            bad("Выберите роль покупателя или сотрудника склада.")
        result = account_token(db, string(data, "name", 48), role, organization)
    elif path.endswith("/token"):
        key = integer(data, "id", 1, 2**31 - 1)
        revoke = data.get("revoke")
        if type(revoke) is not bool:
            bad("Укажите действие для ключа.")
        target = require_row(db.execute("SELECT role FROM accounts WHERE id=? AND organization=?", (key, organization)).fetchone(),
                             "Учётная запись не найдена.")
        if target["role"] == "owner":
            raise Problem(403, "Ключ владельца управляется в командной строке службы.")
        token = None if revoke else secrets.token_urlsafe(32)
        reset_access(db, key, token)
        result = {"id": key, "token": token}
    else:
        result = update_product(db, data, organization)
    record(db, account["id"], path.removeprefix("/v1/"), result["id"])
    return result


class OfficeHandler(BaseHTTPRequestHandler):
    server_version = "CDR"
    sys_version = ""

    def setup(self):
        self.request.settimeout(12)
        super().setup()

    def do_GET(self):
        self.handle_api("GET")

    def do_POST(self):
        self.handle_api("POST")

    def read_body(self, limit=1_048_576):
        if self.headers.get("Transfer-Encoding"):
            bad("Используйте запрос с указанной длиной.")
        if self.headers.get_content_type() != "application/json":
            raise Problem(415, "Ожидается JSON.")
        length = self.headers.get("Content-Length", "")
        if not re.fullmatch(r"[0-9]{1,8}", length):
            raise Problem(411, "Укажите длину запроса.")
        size = int(length)
        if not 1 <= size <= limit:
            raise Problem(413, "Недопустимый размер запроса.")
        try:
            def reject_constant(value):
                raise ValueError(value)

            body = json.loads(self.rfile.read(size).decode("utf-8"), parse_constant=reject_constant)
        except (ValueError, RecursionError):
            bad("Неверный JSON.")
        if not isinstance(body, dict):
            bad("Ожидается объект JSON.")
        return body

    def api_payload(self, method):
        path, separator, query = self.path.partition("?")
        if path not in (GET_ROUTES if method == "GET" else POST_ROUTES):
            raise Problem(404, "Раздел службы не найден.")
        body = {}
        if separator:
            name, _, value = query.partition("=")
            if method == "GET" and path == "/v1/purchases" and query == "mine=1":
                body["mine"] = True
            elif method == "GET" and path == "/v1/admin/analytics" and query in ("days=7", "days=30"):
                body["days"] = int(value)
            elif (method == "GET" and (path, name) in (("/v1/catalog", "organization"), ("/v1/reviews", "organization"),
                                                       ("/v1/purchases", "id"))
                    and re.fullmatch(r"[1-9][0-9]{0,9}", value)):
                body[name] = integer({name: int(value)}, name, 1, 2**31 - 1)
            else:
                bad("Неверный запрос к ведомости.")
        if path in PUBLIC_AUTH:
            self.server.allow_auth(self.client_address[0])
            body = self.read_body(4096)
            if not self.server.password_workers.acquire(blocking=False):
                raise Problem(429, "Контора проверяет другие пароли. Повторите попытку чуть позже.")
            try:
                return password_auth(self.server.db_path, body, path == "/v1/auth/register"), None
            finally:
                self.server.password_workers.release()
        header = self.headers.get("Authorization", "")
        write = method == "POST"
        if write:
            with database(self.server.db_path) as db:
                authenticate(db, header)
            body = self.read_body()
        with database(self.server.db_path, write) as db:
            account = authenticate(db, header)
            if path == "/v1/auth/logout":
                db.execute("DELETE FROM sessions WHERE token_hash=?", (bearer_token(header),))
                return {}, None
            etag = None
            if not write and path in SYNC_ROUTES:
                revision = db.execute("SELECT revision FROM office_state WHERE id=1").fetchone()[0]
                if path == "/v1/admin/analytics":
                    organization = staff_organization(account, ("owner",))
                    last = db.execute("SELECT id FROM catalog_visits WHERE organization=? ORDER BY id DESC LIMIT 1",
                                      (organization,)).fetchone()
                    body["today"] = date.today()
                    revision = f"{revision}:{body['today']}:{last['id'] if last else 0}"
                snapshot = f"{revision}:{account['id']}:{self.path}".encode("utf-8")
                etag = f'W/"{sha256(snapshot).hexdigest()}"'
                if self.headers.get("If-None-Match") == etag:
                    return None, etag
            return dispatch(db, account, method, path, body), etag

    def handle_api(self, method):
        etag = None
        try:
            payload, etag = self.api_payload(method)
            status = 304 if payload is None else 200
        except Problem as error:
            status, payload = error.status, {"error": error.message}
        except (ValueError, UnicodeError, RecursionError):
            status, payload = 400, {"error": "Недопустимые данные запроса."}
        except sqlite3.Error as error:
            self.log_error("SQLite %s", type(error).__name__)
            status, payload = 503, {"error": "Ведомость временно недоступна. Повторите попытку."}
        except TimeoutError:
            status, payload = 408, {"error": "Время ожидания истекло."}
        result = None if status == 304 else json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        try:
            self.send_response(status)
            if result is not None:
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(result)))
            if etag is not None:
                self.send_header("ETag", etag)
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if result is not None:
                self.wfile.write(result)
        except (ConnectionError, TimeoutError):
            return


class OfficeServer(ThreadingHTTPServer):
    request_queue_size = 24

    def __init__(self, address, path, context=None):
        self.db_path = path
        self.tls = context
        self.workers = BoundedSemaphore(24)
        self.password_workers = BoundedSemaphore(3)
        self.auth_lock = Lock()
        self.auth_window = None
        self.auth_hits = {}
        super().__init__(address, OfficeHandler)

    def allow_auth(self, address):
        window = int(monotonic()) // 60
        with self.auth_lock:
            if self.auth_window != window:
                self.auth_window = window
                self.auth_hits.clear()
            attempts = self.auth_hits.get(address, 0)
            if attempts >= 60:
                raise Problem(429, "Слишком много попыток входа. Повторите через минуту.")
            self.auth_hits[address] = attempts + 1

    def process_request(self, request, address):
        if not self.workers.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except Exception:
            self.workers.release()
            raise

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.workers.release()

    def finish_request(self, request, address):
        if self.tls is None:
            super().finish_request(request, address)
            return
        request.settimeout(12)
        try:
            with self.tls.wrap_socket(request, server_side=True) as secure:
                super().finish_request(secure, address)
        except (ssl.SSLError, ConnectionError, TimeoutError):
            return


def owner_login(path, name, login, rotate):
    password = getpass("Пароль директора: ")
    if password != getpass("Повторите пароль: "):
        bad("Пароли не совпадают.")
    login, password = password_data({"login": login, "password": password}, True)
    salt = secrets.token_bytes(16)
    verifier = password_verifier(password, salt)
    with database(path, True) as db:
        account = db.execute("SELECT id,role FROM accounts WHERE name=?", (name,)).fetchone()
        if account is None:
            if rotate:
                raise Problem(404, "Владелец не найден.")
            account_id = db.execute("INSERT INTO accounts(name,role) VALUES (?,'owner')", (name,)).lastrowid
        elif account["role"] != "owner":
            raise Problem(409, "Указанное имя принадлежит другой роли.")
        else:
            account_id = account["id"]
            if rotate:
                reset_access(db, account_id, None)
            elif db.execute("SELECT 1 FROM credentials WHERE account=? AND verifier IS NOT NULL", (account_id,)).fetchone():
                raise Problem(409, "У директора уже задан пароль. Для замены укажите --rotate.")
        save_credentials(db, account_id, login, salt, verifier)
        record(db, account_id, "owner.password_registered", account_id)


def run_server(args, parser):
    initialize(args.db)
    if args.proxy:
        if args.bind != "127.0.0.1" or args.cert or args.key:
            parser.error("--proxy допускается только на 127.0.0.1 без --cert/--key")
        tls = None
    else:
        if not args.cert or not args.key:
            parser.error("Укажите --cert и --key для HTTPS или --proxy для локального HTTPS-прокси")
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.minimum_version = ssl.TLSVersion.TLSv1_2
        tls.load_cert_chain(args.cert, args.key)
    with OfficeServer((args.bind, args.port), args.db, tls) as server:
        print(f"АТС слушает {args.bind}:{server.server_port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


def main():
    parser = argparse.ArgumentParser(description="Служба АТС — Торговая контора")
    parser.add_argument("--db", type=Path, default=ROOT / "data" / "office.sqlite3")
    commands = parser.add_subparsers(dest="command", required=True)
    owner = commands.add_parser("owner", help="Создать владельца и вывести ключ доступа")
    owner.add_argument("name")
    owner.add_argument("--login", metavar="НИК", help="Задать вход директора по нику Minecraft и паролю")
    owner.add_argument("--rotate", action="store_true", help="Сбросить прежний пароль и ключ владельца")
    backup = commands.add_parser("backup", help="Создать согласованную копию SQLite")
    backup.add_argument("destination", type=Path)
    seed = commands.add_parser("seed-catalog", help="Добавить строительные блоки Minecraft 26.3 в ассортимент")
    seed.add_argument("--organization", type=int)
    serve = commands.add_parser("serve", help="Запустить службу")
    serve.add_argument("--bind", default="127.0.0.1")
    serve.add_argument("--port", type=int, default=8765)
    serve.add_argument("--cert", type=Path)
    serve.add_argument("--key", type=Path)
    serve.add_argument("--log", type=Path, help="Сохранять сообщения службы в файл")
    serve.add_argument("--proxy", action="store_true", help="HTTP на 127.0.0.1 за локальным HTTPS-прокси")
    args = parser.parse_args()
    if args.command == "seed-catalog":
        try:
            added, total = seed_catalog(args.db, args.organization)
        except Problem as error:
            parser.exit(1, error.message + "\n")
        print(f"Добавлено товаров: {added}. В справочнике: {total}.")
        return
    if args.command == "backup":
        try:
            backup_database(args.db, args.destination)
        except FileExistsError:
            parser.exit(1, "Файл назначения уже существует. Укажите новый путь.\n")
        except (OSError, sqlite3.Error) as error:
            parser.exit(1, f"Не удалось скопировать базу: {error}\n")
        except Problem as error:
            parser.exit(1, error.message + "\n")
        print(f"Копия SQLite сохранена: {args.destination}")
        return
    if args.command == "owner":
        initialize(args.db)
        try:
            name = string({"name": args.name}, "name", 48)
            if args.login:
                owner_login(args.db, name, args.login, args.rotate)
                print(f"Вход директора по нику {args.login} настроен.")
                return
            with database(args.db, True) as db:
                if args.rotate:
                    row = require_row(db.execute("SELECT id FROM accounts WHERE name=? AND role='owner'",
                                                 (name,)).fetchone(), "Владелец не найден.")
                    token = secrets.token_urlsafe(32)
                    reset_access(db, row["id"], token)
                    record(db, row["id"], "owner.rotate", row["id"])
                else:
                    entry = account_token(db, name, "owner")
                    token = entry["token"]
                    record(db, entry["id"], "owner.create", entry["id"])
        except Problem as error:
            parser.exit(1, error.message + "\n")
        print(token)
        return
    if args.log is None:
        run_server(args, parser)
        return
    args.log.parent.mkdir(parents=True, exist_ok=True)
    with args.log.open("a", encoding="utf-8", buffering=1) as log, redirect_stdout(log), redirect_stderr(log):
        try:
            run_server(args, parser)
        except Exception:
            traceback.print_exc()
            raise SystemExit(1) from None


if __name__ == "__main__":
    main()
