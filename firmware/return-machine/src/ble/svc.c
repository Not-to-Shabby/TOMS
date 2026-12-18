#include "svc.h"
#include "ota.h"
#include "ota_ui.h"
#include "buzzer.h"
#include "display_test.h"
#include "pn532.h"
#include "power_mon.h"
#include "readstore.h"
#include "trial.h"

#include <errno.h>
#include <string.h>
#include <zephyr/bluetooth/bluetooth.h>
#include <zephyr/bluetooth/conn.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/bluetooth/hci.h>
#include <zephyr/bluetooth/uuid.h>
#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/settings/settings.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/sys/printk.h> /* snprintk */
LOG_MODULE_REGISTER(ble_svc, LOG_LEVEL_INF);

#include <toms/clock.h>
#include <toms/authz.h>
#include <toms/codec.h>
#include <toms/keyring.h>
#include <toms/late.h>
#include <toms/pairing.h>
#include <toms/sig.h>
#include <toms/state_table.h>
#include <toms/wire.h>

#define TOMS_FW_MAJOR 0
#define TOMS_FW_MINOR 1
#define TOMS_FW_PATCH 0

/* UUID base "TOMS RETURN MACHINE": 544F4D53-5245-5455-524E-414348494Exx,
 * where xx is the characteristic suffix (see PROTOCOL.md). */
#define TOMS_UUID(suffix) \
	BT_UUID_128_ENCODE(0x544F4D53, 0x5245, 0x5455, 0x524E, (0x414348494E00ull | (suffix)))
#define TOMS_UUID_SVC TOMS_UUID(0x45)

/* Writes need an encrypted (bonded) link in a field build. */
#define WRITE_PERM (IS_ENABLED(CONFIG_TOMS_DEV_MODE) ? BT_GATT_PERM_WRITE : BT_GATT_PERM_WRITE_ENCRYPT)

#define CHAR_STATE_UPDATE 0x02
#define CHAR_PAID_REPLY 0x04
#define CHAR_TIME_SYNC 0x06
#define CHAR_CONFIG 0x07
#define CHAR_ACK 0x08
#define CHAR_SIM_CARD 0x0B
#define CHAR_OTA_CONTROL 0x0C
#define CHAR_OTA_DATA 0x0D
#define CHAR_DIAG 0x0E

/* diag command that provisions the per-machine signing key (once, encrypted link only) */
#define DIAG_CMD_PROVISION_KEY 0x06

#define ATT_HEADER 3 /* opcode + handle */

static struct bt_conn *current_conn;
static char adv_name[24];
static bool advertising;

static bool card_notify;
static bool check_notify;
static bool hb_notify;
static bool ack_notify;
static bool ota_notify;
static bool diag_notify;
static rm_ble_diag_cmd_cb_t diag_cb;

static uint32_t rx_writes;
static uint32_t rx_rejected;
static uint8_t last_write_char;
static uint32_t tx_card;
static uint32_t tx_heartbeat;
static uint32_t state_acked;
static uint32_t read_acked;

static struct toms_state_table table;
static struct toms_config_msg cfg;
static struct toms_clock rm_clock;
static K_MUTEX_DEFINE(table_lock);

static rm_ble_sim_card_cb_t sim_cb;

/* paid_check / paid_reply rendezvous */
static K_SEM_DEFINE(reply_sem, 0, 1);
static atomic_t check_seq_counter;
static volatile bool waiting_reply;
static volatile uint32_t pending_seq;
static volatile uint8_t reply_verdict;
static uint32_t paid_sent;
static uint32_t paid_replied;
static uint32_t paid_timeouts;

/* Layout this connection uses (v1 until the phone asks for v2) and replies that came too late. */
static struct toms_wire wire;
static struct toms_late late;
static struct k_spinlock late_lock;

static ssize_t write_handler(struct bt_conn *conn, const struct bt_gatt_attr *attr,
			     const void *buf, uint16_t len, uint16_t offset, uint8_t flags);
static ssize_t read_info(struct bt_conn *conn, const struct bt_gatt_attr *attr, void *buf,
			 uint16_t len, uint16_t offset);

static void ccc_card(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	card_notify = (value & BT_GATT_CCC_NOTIFY) != 0;
	LOG_INF("card_read notifications %s", card_notify ? "on" : "off");
}

static void ccc_check(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	check_notify = (value & BT_GATT_CCC_NOTIFY) != 0;
	LOG_INF("paid_check notifications %s", check_notify ? "on" : "off");
}

static void ccc_heartbeat(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	hb_notify = (value & BT_GATT_CCC_NOTIFY) != 0;
	LOG_INF("heartbeat notifications %s", hb_notify ? "on" : "off");
}

static void ccc_ota(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	ota_notify = (value & BT_GATT_CCC_NOTIFY) != 0;
	LOG_INF("ota_control notifications %s", ota_notify ? "on" : "off");
}

static void ccc_diag(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	diag_notify = (value & BT_GATT_CCC_NOTIFY) != 0;
	LOG_INF("diag notifications %s", diag_notify ? "on" : "off");
}

static void ccc_ack(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	ack_notify = (value & BT_GATT_CCC_NOTIFY) != 0;
	LOG_INF("rm_ack notifications %s", ack_notify ? "on" : "off");
}

BT_GATT_SERVICE_DEFINE(rm_svc,
	BT_GATT_PRIMARY_SERVICE(BT_UUID_DECLARE_128(TOMS_UUID_SVC)),
	/* 01 card_read: RM -> phone, notify */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x01)),
		BT_GATT_CHRC_NOTIFY, BT_GATT_PERM_READ, NULL, NULL, NULL),
	BT_GATT_CCC(ccc_card, BT_GATT_PERM_READ | WRITE_PERM),
	/* 02 state_update: phone -> RM, write */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x02)),
		BT_GATT_CHRC_WRITE | BT_GATT_CHRC_WRITE_WITHOUT_RESP,
		WRITE_PERM, NULL, write_handler, (void *)CHAR_STATE_UPDATE),
	/* 03 paid_check: RM -> phone, notify (the RM asks, the phone answers on 04) */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x03)),
		BT_GATT_CHRC_NOTIFY, BT_GATT_PERM_READ, NULL, NULL, NULL),
	BT_GATT_CCC(ccc_check, BT_GATT_PERM_READ | WRITE_PERM),
	/* 04 paid_reply: phone -> RM, write */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x04)),
		BT_GATT_CHRC_WRITE | BT_GATT_CHRC_WRITE_WITHOUT_RESP,
		WRITE_PERM, NULL, write_handler, (void *)CHAR_PAID_REPLY),
	/* 05 heartbeat: RM -> phone, notify */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x05)),
		BT_GATT_CHRC_NOTIFY, BT_GATT_PERM_READ, NULL, NULL, NULL),
	BT_GATT_CCC(ccc_heartbeat, BT_GATT_PERM_READ | WRITE_PERM),
	/* 06 time_sync: phone -> RM, write */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x06)),
		BT_GATT_CHRC_WRITE, WRITE_PERM, NULL, write_handler, (void *)CHAR_TIME_SYNC),
	/* 07 config: phone -> RM, write */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x07)),
		BT_GATT_CHRC_WRITE, WRITE_PERM, NULL, write_handler, (void *)CHAR_CONFIG),
	/* 08 ack: phone -> RM, write */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x08)),
		BT_GATT_CHRC_WRITE, WRITE_PERM, NULL, write_handler, (void *)CHAR_ACK),
	/* 09 device_info: read, no pairing needed so the app can check the
	 * protocol version before it bonds */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x09)),
		BT_GATT_CHRC_READ, BT_GATT_PERM_READ, read_info, NULL, NULL),
	/* 0A rm_ack: RM -> phone, notify (answers state_update) */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x0A)),
		BT_GATT_CHRC_NOTIFY, BT_GATT_PERM_READ, NULL, NULL, NULL),
	BT_GATT_CCC(ccc_ack, BT_GATT_PERM_READ | WRITE_PERM),
	/* 0B sim_card: phone -> RM, write (dev mode only) */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x0B)),
		BT_GATT_CHRC_WRITE, WRITE_PERM, NULL, write_handler, (void *)CHAR_SIM_CARD),
	/* 0C ota_control: phone -> RM write, RM -> phone notify (firmware update, ota.c) */
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x0C)),
		BT_GATT_CHRC_WRITE | BT_GATT_CHRC_NOTIFY, WRITE_PERM, NULL, write_handler,
		(void *)CHAR_OTA_CONTROL),
	BT_GATT_CCC(ccc_ota, BT_GATT_PERM_READ | WRITE_PERM),
		/* 0D ota_data: phone -> RM, write without response (image chunks) */
		BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x0D)),
			BT_GATT_CHRC_WRITE_WITHOUT_RESP, WRITE_PERM, NULL, write_handler,
			(void *)CHAR_OTA_DATA),
		/* 0E diag: phone -> RM write/notify (diagnostic tools: buzzer, screen, nfc, button) */
		BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(TOMS_UUID(0x0E)),
			BT_GATT_CHRC_WRITE | BT_GATT_CHRC_WRITE_WITHOUT_RESP | BT_GATT_CHRC_NOTIFY,
			WRITE_PERM, NULL, write_handler, (void *)CHAR_DIAG),
		BT_GATT_CCC(ccc_diag, BT_GATT_PERM_READ | WRITE_PERM),
	);

static int notify_uuid(const struct bt_uuid *uuid, bool subscribed, const uint8_t *data,
		       size_t len)
{
	if (current_conn == NULL || !subscribed) {
		return -ENOTCONN;
	}
	if (len + ATT_HEADER > bt_gatt_get_mtu(current_conn)) {
		return -EMSGSIZE;
	}
	/* len is below the MTU (at most 65) after the check above. */
	return bt_gatt_notify_uuid(current_conn, uuid, rm_svc.attrs, data, (uint16_t)len);
}

#define NOTIFY(suffix, subscribed, data, len) \
	notify_uuid(BT_UUID_DECLARE_128(TOMS_UUID(suffix)), (subscribed), (data), (len))

/* Frames RM -> phone carry the 8-byte trailer once a key is provisioned. The phone's decoders
 * ignore bytes after the fields they read (RmProtocol.kt), so a signed frame still parses. */
#define MAX_FRAME 48

static uint32_t unsigned_writes;
static uint32_t bad_sigs;

static bool signing_on(void)
{
	uint8_t key[TOMS_SIG_KEY_LEN];
	bool on = keystore_get(key);

	memset(key, 0, sizeof(key));
	return on;
}

static int notify_signed(uint8_t suffix, bool subscribed, const uint8_t *data, size_t len)
{
	uint8_t key[TOMS_SIG_KEY_LEN];
	uint8_t frame[MAX_FRAME + TOMS_SIG_LEN];

	if (len > MAX_FRAME) {
		return -EMSGSIZE;
	}
	if (!keystore_get(key)) {
		return notify_uuid(BT_UUID_DECLARE_128(TOMS_UUID(suffix)), subscribed, data, len);
	}
	memcpy(frame, data, len);
	int n = toms_sig_append(key, sizeof(key), suffix, frame, len, sizeof(frame));

	memset(key, 0, sizeof(key));
	if (n < 0) {
		return n;
	}
	return notify_uuid(BT_UUID_DECLARE_128(TOMS_UUID(suffix)), subscribed, frame, (size_t)n);
}

/* A write that carries a trailer must have a valid one. The phone does not sign yet, so an
 * unsigned write is still accepted; that gap is listed in the PR. */
static int verify_write(uint8_t suffix, const uint8_t *data, uint16_t len, int consumed)
{
	if (consumed < 0) {
		return consumed;
	}
	if (!keystore_present()) {
		return 0;
	}
	int rc = keystore_check(suffix, data, len, (size_t)consumed);

	if (rc == TOMS_SIG_ABSENT) {
		unsigned_writes++;
		return 0;
	}
	if (rc < 0) {
		bad_sigs++;
		LOG_WRN("write to 0x%02x: bad signature", suffix);
		return -EACCES;
	}
	return 0;
}

static void send_rm_ack(uint8_t kind, uint32_t value)
{
	uint8_t frame[5];
	int len = toms_codec_encode_ack(frame, sizeof(frame), kind, value);

	if (len > 0) {
		int rc = notify_signed(0x0A, ack_notify, frame, (size_t)len);
		if (rc != 0 && rc != -ENOTCONN) {
			LOG_WRN("rm_ack notify failed (%d)", rc);
		}
	}
}

static ssize_t read_info(struct bt_conn *conn, const struct bt_gatt_attr *attr, void *buf,
			 uint16_t len, uint16_t offset)
{
	struct toms_device_info info = {
		.protocol_version = TOMS_PROTOCOL_VERSION,
		.fw_major = TOMS_FW_MAJOR,
		.fw_minor = TOMS_FW_MINOR,
		.fw_patch = TOMS_FW_PATCH,
		.flags = (uint8_t)((IS_ENABLED(CONFIG_TOMS_DEV_MODE) ? TOMS_INFO_FLAG_DEV_MODE : 0) |
				   (signing_on() ? TOMS_INFO_FLAG_SIGNED : 0)),
		.max_state_entries = TOMS_STATE_TABLE_MAX,
	};
	uint8_t frame[8];
	int n = toms_codec_encode_device_info(frame, sizeof(frame), &info);

	if (n < 0) {
		return BT_GATT_ERR(BT_ATT_ERR_UNLIKELY);
	}
	return bt_gatt_attr_read(conn, attr, buf, len, offset, frame, (uint16_t)n);
}

static int handle_state_update(const uint8_t *data, uint16_t len)
{
	/* Static: the BT RX thread has a small stack and writes are serialized. */
	static struct toms_state_entry entries[TOMS_STATE_TABLE_MAX];
	uint32_t version;
	bool snapshot;
	uint16_t count;

	int rc = toms_codec_decode_state_update(data, len, &version, &snapshot, entries,
						ARRAY_SIZE(entries), &count);
	if (rc < 0) {
		LOG_WRN("state_update malformed (%d)", rc);
		return rc;
	}
	rc = verify_write(CHAR_STATE_UPDATE, data, len, rc);
	if (rc < 0) {
		return rc;
	}

	k_mutex_lock(&table_lock, K_FOREVER);
	rc = toms_state_table_apply(&table, version, snapshot, entries, count);
	uint16_t total = table.count;
	k_mutex_unlock(&table_lock);
	if (rc != 0) {
		LOG_WRN("state_update v%u rejected (%d)", (unsigned int)version, rc);
		return rc;
	}
	LOG_INF("state_update v%u applied: %s, %u entries, table now %u", (unsigned int)version,
		snapshot ? "snapshot" : "delta", count, total);
	send_rm_ack(TOMS_ACK_STATE, version);
	return 0;
}

static int handle_paid_reply(const uint8_t *data, uint16_t len)
{
	uint32_t seq;
	uint8_t verdict;

	int used = toms_codec_decode_paid_reply(data, len, &seq, &verdict);

	if (used < 0 || verdict > TOMS_VERDICT_ALREADY_RETURNED) {
		return -EINVAL;
	}
	if (verify_write(CHAR_PAID_REPLY, data, len, used) < 0) {
		return -EACCES;
	}
	k_spinlock_key_t key = k_spin_lock(&late_lock);
	bool match = waiting_reply && seq == pending_seq;
	bool was_late = false;

	if (match) {
		reply_verdict = verdict;
		/* Given inside the lock: the waiter's timeout path takes this lock before it decides
		 * the check timed out, so it either sees this reply or this code sees its timeout. */
		k_sem_give(&reply_sem);
	} else {
		was_late = toms_late_on_reply(&late, seq);
	}
	k_spin_unlock(&late_lock, key);

	if (match) {
		/* in time: nothing more to do */
	} else if (was_late) {
		/* The unverified tone was already played; the alarm is not touched, the reply is only
		 * counted (heartbeat late_replies). */
		LOG_INF("paid_reply %u arrived late: counted, nothing else changes", (unsigned int)seq);
	} else {
		LOG_INF("paid_reply %u ignored (unknown)", (unsigned int)seq);
	}
	return 0;
}

static int handle_time_sync(const uint8_t *data, uint16_t len)
{
	uint32_t epoch;
	uint16_t rem;

	int used = toms_codec_decode_time_sync(data, len, &epoch, &rem);

	if (used < 0) {
		return -EINVAL;
	}
	if (verify_write(CHAR_TIME_SYNC, data, len, used) < 0) {
		return -EACCES;
	}
	int rc = toms_clock_sync(&rm_clock, epoch, rem, k_uptime_get());
	if (rc == 0) {
		LOG_INF("time synced: epoch %u.%03u", (unsigned int)epoch, rem);
	}
	return rc;
}

static int handle_config(const uint8_t *data, uint16_t len)
{
	struct toms_config_msg next;

	if (toms_codec_decode_config(data, len, &next) < 0) {
		return -EINVAL;
	}
	cfg = next;
	LOG_INF("config: vehicle id %u bytes, tones 0x%02x, paid timeout %u ms, heartbeat %u s",
		cfg.vehicle_id_len, cfg.tones_mask, cfg.paid_timeout_ms, cfg.heartbeat_interval_s);
	return 0;
}

static int handle_ack(const uint8_t *data, uint16_t len)
{
	uint8_t kind;
	uint32_t value;

	int used = toms_codec_decode_ack(data, len, &kind, &value);

	if (used < 0) {
		return -EINVAL;
	}
	if (verify_write(CHAR_ACK, data, len, used) < 0) {
		return -EACCES;
	}
	if (kind == TOMS_ACK_STATE) {
		state_acked = value;
	} else if (kind == TOMS_ACK_READ) {
		read_acked = value;
		(void)readstore_ack(value); /* frees every stored read up to and including value */
	} else {
		return -EINVAL;
	}
	LOG_INF("phone ack kind %u value %u", kind, (unsigned int)value);
	return 0;
}

static int handle_sim_card(const uint8_t *data, uint16_t len)
{
	uint8_t uid[TOMS_UID_MAX];
	uint8_t uid_len;

	if (!IS_ENABLED(CONFIG_TOMS_DEV_MODE)) {
		return -EACCES;
	}
	if (toms_codec_decode_uid(data, len, uid, &uid_len) < 0) {
		return -EINVAL;
	}
	if (sim_cb != NULL) {
		sim_cb(uid, uid_len);
	}
	return 0;
}

/* Set by diag command 0x00 on an authenticated link; cleared on disconnect. */
static bool diag_authenticated;

/* ---- pairing window and the one bond -------------------------------------------------------- */
static struct toms_pair_window pair_window;
static struct k_spinlock pair_lock;

static void count_bond_cb(const struct bt_bond_info *info, void *user_data)
{
	ARG_UNUSED(info);
	(*(uint8_t *)user_data)++;
}

static uint8_t bond_count(void)
{
	uint8_t n = 0;

	bt_foreach_bond(BT_ID_DEFAULT, count_bond_cb, &n);
	return n;
}

/* Opens the window (called from main when the button was held at power-up). */
void rm_ble_open_pairing(void)
{
	k_spinlock_key_t key = k_spin_lock(&pair_lock);

	toms_pair_window_open(&pair_window, (uint32_t)k_uptime_get(),
			      CONFIG_TOMS_PAIR_WINDOW_S * 1000u);
	k_spin_unlock(&pair_lock, key);
	LOG_INF("pairing window open for %u s", (unsigned int)CONFIG_TOMS_PAIR_WINDOW_S);
}

/* Forgets the bond, and only the bond. The signing key lives in the settings record `toms/k/keys`,
 * which this does not read or write; bt_unpair() removes the stack's own `bt/keys/...` and
 * `bt/ccc/...` records. A connected central is disconnected by the stack. The pairing window is
 * closed here: the caller opens a fresh one after the LCD has said BOND CLEARED. Returns the number
 * of bonds still stored (0 = cleared), or a negative errno. */
int rm_ble_forget_bond(void)
{
	k_spinlock_key_t key = k_spin_lock(&pair_lock);

	toms_pair_window_close(&pair_window);
	k_spin_unlock(&pair_lock, key);

	int rc = bt_unpair(BT_ID_DEFAULT, BT_ADDR_LE_ANY);

	if (rc != 0) {
		LOG_ERR("bt_unpair failed (%d)", rc);
		return rc;
	}
	uint8_t left = bond_count();

	LOG_WRN("bond cleared by the button hold; %u bond(s) left; the signing key is untouched", left);
	return left;
}

uint32_t rm_ble_pairing_left_ms(void)
{
	k_spinlock_key_t key = k_spin_lock(&pair_lock);
	uint32_t left = toms_pair_window_left_ms(&pair_window, (uint32_t)k_uptime_get());

	k_spin_unlock(&pair_lock, key);
	return left;
}

/* The link level this connection has reached now. */
static uint8_t link_level(void)
{
	return current_conn == NULL ? 0 : (uint8_t)bt_conn_get_security(current_conn);
}

static bool link_bonded(void)
{
	const bt_addr_le_t *dst = current_conn != NULL ? bt_conn_get_dst(current_conn) : NULL;

	return dst != NULL && bt_le_bond_exists(BT_ID_DEFAULT, dst);
}

/* The diag value's own signature. Same rule as every other signed value: key in force or the
 * previous key during grace. consumed = the command byte plus its argument bytes (05 00 = 2). */
static int diag_sig(const uint8_t *data, uint16_t len, size_t consumed)
{
	if (!keystore_present()) {
		return consumed == len ? TOMS_SIG_ABSENT : -EINVAL;
	}
	return keystore_check(TOMS_DIAG_SUFFIX, data, len, consumed);
}

/* Every diag command goes through here before it does anything. Returns true to go on. */
static bool diag_allowed(const uint8_t *data, uint16_t len, uint8_t cmd, size_t consumed)
{
	struct toms_authz_in in = {
		.cmd = cmd,
		.link_level = link_level(),
		.required_level = CONFIG_TOMS_AUTH_LEVEL,
		.dev_mode = IS_ENABLED(CONFIG_TOMS_DEV_MODE),
		.key_present = keystore_present(),
		.sig = TOMS_SIG_ABSENT,
		.bonded = link_bonded(),
		.session_open = diag_authenticated,
		.local_diag_mode = display_is_diag_mode(),
	};

	if (cmd == TOMS_DIAG_ALARM_CLEAR && in.key_present) {
		in.sig = diag_sig(data, len, consumed);
	}
	switch (toms_authz_diag(&in)) {
	case TOMS_AUTHZ_ALLOW:
		return true;
	case TOMS_AUTHZ_ALLOW_UNSIGNED_INTERIM:
		LOG_WRN("diag 05 accepted UNSIGNED (interim rule: bonded central with an open session)");
		return true;
	case TOMS_AUTHZ_DENY_LINK:
		LOG_WRN("diag 0x%02X refused: link level %u, need %u", cmd, in.link_level,
			(unsigned int)CONFIG_TOMS_AUTH_LEVEL);
		break;
	case TOMS_AUTHZ_DENY_UNSIGNED:
		LOG_WRN("diag 05 refused: a key exists and the command is not signed");
		break;
	case TOMS_AUTHZ_DENY_BAD_SIG:
		bad_sigs++;
		LOG_WRN("diag 0x%02X refused: bad signature", cmd);
		break;
	case TOMS_AUTHZ_DENY_NO_SESSION:
		LOG_WRN("diag 0x%02X refused: no diagnostic session", cmd);
		break;
	}
	return false;
}

static int handle_diag(const uint8_t *data, uint16_t len)
{
	if (len < 1) {
		return -EINVAL;
	}
	uint8_t cmd = data[0];
	uint8_t arg = (len >= 2) ? data[1] : 0;

	/* Command 0x00: open a diagnostic session and turn the machine's diagnostic mode on (what the
	 * diagnostic app expects on connect). The authorization is the link: a write to this
	 * characteristic already needs an encrypted, bonded connection (the passkey is shown on the
	 * LCD and confirmed at the machine), and the same is checked here. Bytes after the command
	 * are ignored: older apps send a fixed code there, it is not checked, so there is no secret
	 * in the image. */
	if (cmd == 0x00) {
		bool ok = diag_allowed(data, len, cmd, 1);

		diag_authenticated = ok;
		if (ok) {
			display_set_diag_mode(true);
		}
		LOG_INF("diag: session %s", ok ? "opened (authenticated link)" : "refused (link not authenticated)");
		uint8_t rsp[4] = { 0x80, 0x00, (uint8_t)(ok ? 0x01 : 0x00), (uint8_t)(ok ? 0x00 : 0xFF) };

		(void)NOTIFY(0x0E, diag_notify, rsp, sizeof(rsp));
		return ok ? 0 : -EACCES;
	}

	/* Command 0x05: Clear / Silence Unpaid Alarm (allowed for conductors anytime) */
	if (cmd == 0x05) {
		/* 05 00, plus the 8-byte signature once the machine has a key. */
		if (!diag_allowed(data, len, cmd, 2)) {
			uint8_t nack[4] = { 0x85, 0x00, 0x00, 0xFF };

			(void)NOTIFY(0x0E, diag_notify, nack, sizeof(nack));
			return -EACCES;
		}
		buzzer_alarm_stop();
		display_clear_alarm();
		LOG_INF("diag: unpaid alarm cleared/silenced by phone");
		uint8_t ack[4] = { 0x85, 0x00, 0x00, 0x00 };
		(void)NOTIFY(0x0E, diag_notify, ack, sizeof(ack));
		return 0;
	}

	/* Command 0x07: choose the message layout for this connection (wire v1 or v2, PROTOCOL.md
	 * section 7). A connection starts on v1, the layout the shipped phone parses. */
	if (cmd == TOMS_DIAG_CMD_WIRE) {
		if (!diag_allowed(data, len, cmd, len)) {
			uint8_t nack[4] = { TOMS_DIAG_WIRE_REPLY, 0xFF, wire.version, 2 };

			(void)NOTIFY(0x0E, diag_notify, nack, sizeof(nack));
			return -EACCES;
		}
		uint8_t rsp[4];
		uint8_t st = toms_wire_handle_select(&wire, data, len, rsp);

		LOG_INF("diag: wire layout select -> status %u, v%u in force", st, wire.version);
		(void)NOTIFY(0x0E, diag_notify, rsp, sizeof(rsp));
		return st == TOMS_WIRE_OK ? 0 : -EINVAL;
	}

	/* Command 0x08: replace the signing key. 08 || new key (32) || 8-byte signature made with the key
	 * in force over (0x0E || 08 || new key). The reply is [0x88, status, grace, 0]. The previous key
	 * stays valid until the first value signed with the new one arrives, so a replace the phone
	 * never confirmed cannot lock it out. */
	if (cmd == TOMS_DIAG_KEY_REPLACE) {
		uint8_t status = TOMS_REPLACE_REFUSED;
		bool grace = false;

		if (diag_allowed(data, len, cmd, len)) {
			status = keystore_replace(data, len, &grace);
			LOG_INF("diag: key replace -> status %u, grace %d", status, grace);
		}
		uint8_t rsp[4] = { 0x88, status, (uint8_t)(grace ? 1 : 0), 0 };

		(void)NOTIFY(0x0E, diag_notify, rsp, sizeof(rsp));
		return status == TOMS_REPLACE_OK ? 0 : -EACCES;
	}

	/* Command 0x06: store the per-machine signing key. Once, and only on an authenticated link;
	 * the key arrives over the air at enrollment and is never part of the image. */
	if (cmd == DIAG_CMD_PROVISION_KEY) {
		uint8_t st = 0xFF;

		if (len == 1u + TOMS_SIG_KEY_LEN && diag_allowed(data, len, cmd, len)) {
			int krc = keystore_provision(&data[1]);

			st = (krc == 0) ? 0 : (krc == -EEXIST ? 1 : 2);
		}
		uint8_t ack[4] = { 0x86, st, 0x00, 0x00 };

		(void)NOTIFY(0x0E, diag_notify, ack, sizeof(ack));
		return st == 0 ? 0 : -EACCES;
	}

	/* Bench commands 0x01..0x04: a dev build, or a session opened with command 0x00 */
	if (!diag_allowed(data, len, cmd, len)) {
		LOG_WRN("diag: cmd 0x%02X rejected (machine diagnostic mode is off)", cmd);
		uint8_t nack[4] = { (uint8_t)(0x80 | cmd), 0x00, 0x00, 0xFF };
		(void)NOTIFY(0x0E, diag_notify, nack, sizeof(nack));
		return -EACCES;
	}

	LOG_INF("diag cmd 0x%02X arg 0x%02X", cmd, arg);

	if (diag_cb != NULL) {
		diag_cb(cmd, arg);
	}

	switch (cmd) {
	case 0x01: /* Buzzer test */
		buzzer_play(arg <= TOMS_TONE_DUPLICATE ? (enum toms_tone)arg : TOMS_TONE_OK);
		break;
	case 0x02: /* Screen test: next page */
		display_test_next();
		break;
	case 0x03: /* Screen test: toggle backlight */
		display_test_backlight_toggle();
		break;
#if defined(CONFIG_TOMS_INA219)
	case TOMS_DIAG_POWER: { /* power monitor: read-only, numbers only (no key, bond or card data) */
		struct toms_ina_snap sn;
		uint8_t reply[TOMS_INA_REPLY_LEN];

		power_mon_snapshot(&sn);
		int n = toms_ina_encode_reply(reply, sizeof(reply), &sn);

		if (n > 0) {
			(void)NOTIFY(0x0E, diag_notify, reply, (size_t)n);
		}
		return 0;
	}
#endif
	case 0x04: { /* NFC health test */
		uint8_t ver[4] = {0};
		int nfc_rc = pn532_get_firmware_version(ver);
		uint8_t ack[6] = { 0x84, (uint8_t)(nfc_rc == 0 ? 0 : 3), ver[0], ver[1], ver[2], ver[3] };
		(void)NOTIFY(0x0E, diag_notify, ack, sizeof(ack));
		return 0;
	}
	default:
		break;
	}

	uint8_t ack[4] = { 0x80 | cmd, arg, 0x00, 0x00 };
	(void)NOTIFY(0x0E, diag_notify, ack, sizeof(ack));
	return 0;
}

static ssize_t write_handler(struct bt_conn *conn, const struct bt_gatt_attr *attr,
			     const void *buf, uint16_t len, uint16_t offset, uint8_t flags)
{
	ARG_UNUSED(flags);

	if (offset != 0) {
		return BT_GATT_ERR(BT_ATT_ERR_INVALID_OFFSET);
	}

	uint8_t which = (uint8_t)(uintptr_t)attr->user_data;
	int rc;

	rx_writes++;
	last_write_char = which;

	switch (which) {
	case CHAR_STATE_UPDATE:
		rc = handle_state_update(buf, len);
		break;
	case CHAR_PAID_REPLY:
		rc = handle_paid_reply(buf, len);
		break;
	case CHAR_TIME_SYNC:
		rc = handle_time_sync(buf, len);
		break;
	case CHAR_CONFIG:
		rc = handle_config(buf, len);
		break;
	case CHAR_ACK:
		rc = handle_ack(buf, len);
		break;
	case CHAR_SIM_CARD:
		rc = handle_sim_card(buf, len);
		break;
	case CHAR_OTA_CONTROL:
		rc = rm_ota_control_write(conn, buf, len);
		break;
		case CHAR_OTA_DATA:
			rc = rm_ota_data_write(conn, buf, len);
			break;
		case CHAR_DIAG:
			rc = handle_diag(buf, len);
			break;
		default:
		rc = -EINVAL;
		break;
	}

	if (rc != 0) {
		rx_rejected++;
		LOG_WRN("write to 0x%02x rejected (%d)", which, rc);
		if (rc == -EACCES) {
			return BT_GATT_ERR(BT_ATT_ERR_WRITE_NOT_PERMITTED);
		}
		return BT_GATT_ERR(BT_ATT_ERR_VALUE_NOT_ALLOWED);
	}
	return len;
}

static int start_advertising(void)
{
	static const uint8_t flags[] = {BT_LE_AD_GENERAL | BT_LE_AD_NO_BREDR};
	static const uint8_t svc_uuid[] = {TOMS_UUID_SVC};
	static const struct bt_data ad[] = {
		BT_DATA(BT_DATA_FLAGS, flags, sizeof(flags)),
		BT_DATA(BT_DATA_UUID128_ALL, svc_uuid, sizeof(svc_uuid)),
	};
	/* The 128-bit UUID fills most of the advertising packet, so the name
	 * goes in the scan response. */
	static struct bt_data sd[1];

	sd[0] = (struct bt_data)BT_DATA(BT_DATA_NAME_COMPLETE, adv_name, strlen(adv_name));

	int rc = bt_le_adv_start(BT_LE_ADV_PARAM(BT_LE_ADV_OPT_CONN, 800, 800, NULL), ad,
				 ARRAY_SIZE(ad), sd, ARRAY_SIZE(sd));
	advertising = (rc == 0);
	if (rc != 0) {
		LOG_ERR("advertising failed (rc=%d)", rc);
	}
	return rc;
}

static void connected(struct bt_conn *conn, uint8_t err)
{
	if (err != 0) {
		LOG_WRN("connection failed (err 0x%02x)", err);
		return;
	}
	current_conn = bt_conn_ref(conn);
	advertising = false;
	toms_wire_reset(&wire); /* every connection starts on v1 */
	LOG_INF("phone connected");
}

static void disconnected(struct bt_conn *conn, uint8_t reason)
{
	ARG_UNUSED(conn);
	LOG_INF("phone disconnected (reason 0x%02x)", reason);
	if (current_conn != NULL) {
		bt_conn_unref(current_conn);
		current_conn = NULL;
	}
	card_notify = false;
	check_notify = false;
	hb_notify = false;
	ack_notify = false;
	ota_notify = false;
	diag_notify = false;
	diag_authenticated = false;
	toms_wire_reset(&wire);
	display_set_diag_mode(false); /* the session ends with the link */
}

/* The connection object is free again: advertise for the next connection. */
static void recycled(void)
{
	if (start_advertising() == 0) {
		LOG_INF("advertising again as %s", adv_name);
	}
}

BT_CONN_CB_DEFINE(conn_cb) = {
	.connected = connected,
	.disconnected = disconnected,
	.recycled = recycled,
};

/* Pairing: without callbacks the board advertises "no input, no output", and Android's
 * createBond asks for an authenticated pairing, which cannot use that - the pairing is
 * rejected (SMP_PAIR_AUTH_FAIL, shown as "wrong passkey"). Claiming display+yes/no and
 * auto-confirming makes numeric comparison work: the phone shows 6 digits, the user
 * taps Pair, and the bond stores on both sides. */
static void auth_passkey_display(struct bt_conn *conn, unsigned int passkey)
{
	LOG_INF("pairing passkey %06u (shown on the LCD)", passkey);
	ota_ui_show_pair(passkey);
}

static void auth_passkey_confirm(struct bt_conn *conn, unsigned int passkey)
{
	LOG_INF("pairing passkey %06u: displaying on LCD and confirming", passkey);
	ota_ui_show_pair(passkey);
	bt_conn_auth_passkey_confirm(conn);
}

static void auth_cancel(struct bt_conn *conn)
{
	LOG_INF("pairing cancelled by the phone");
	ota_ui_clear_pair();
}

/* (BT_SECURITY_ERR_PAIR_NOT_ALLOWED goes out as SMP "Unspecified Reason", 0x08.)
 * Who may start a pairing: only while the window is open (button held at power-up), only a peer that
 * can take part in an authenticated pairing, and only one bond (the same peer may pair again). */
static enum bt_security_err auth_pairing_accept(struct bt_conn *conn,
						const struct bt_conn_pairing_feat *const feat)
{
	const bt_addr_le_t *dst = bt_conn_get_dst(conn);
	bool peer_bonded = dst != NULL && bt_le_bond_exists(BT_ID_DEFAULT, dst);
	uint8_t io = feat != NULL ? feat->io_capability : TOMS_IO_NO_INPUT_NO_OUTPUT;

	k_spinlock_key_t key = k_spin_lock(&pair_lock);
	enum toms_pair_verdict v = toms_pair_decide(&pair_window, (uint32_t)k_uptime_get(), io,
						    bond_count(), peer_bonded);

	k_spin_unlock(&pair_lock, key);
	switch (v) {
	case TOMS_PAIR_ALLOW:
		LOG_INF("pairing accepted (window open, io %u, bonded peer %d)", io, peer_bonded);
		return BT_SECURITY_ERR_SUCCESS;
	case TOMS_PAIR_DENY_CLOSED:
		LOG_WRN("pairing refused: the pairing window is closed (hold the button at power-up)");
		break;
	case TOMS_PAIR_DENY_IO:
		LOG_WRN("pairing refused: peer io capability %u cannot do an authenticated pairing", io);
		break;
	case TOMS_PAIR_DENY_FULL:
		LOG_WRN("pairing refused: the one bond is taken by another central");
		break;
	}
	return BT_SECURITY_ERR_PAIR_NOT_ALLOWED;
}

static struct bt_conn_auth_cb auth_cb = {
	.pairing_accept = auth_pairing_accept,
	.passkey_display = auth_passkey_display,
	.passkey_confirm = auth_passkey_confirm,
	.cancel = auth_cancel,
};

static void auth_pairing_complete(struct bt_conn *conn, bool bonded)
{
	LOG_INF("pairing complete (bonded=%d)", bonded);
	ota_ui_clear_pair();
	if (bonded) {
		/* the bond is made: close the window, nobody else can join */
		k_spinlock_key_t key = k_spin_lock(&pair_lock);

		toms_pair_window_close(&pair_window);
		k_spin_unlock(&pair_lock, key);
	}
}

static void auth_pairing_failed(struct bt_conn *conn, enum bt_security_err reason)
{
	LOG_WRN("pairing failed (reason %d)", (int)reason);
	ota_ui_clear_pair();
}

static struct bt_conn_auth_info_cb auth_info_cb = {
	.pairing_complete = auth_pairing_complete,
	.pairing_failed = auth_pairing_failed,
};

static void make_name(char *out, size_t cap)
{
	bt_addr_le_t addrs[1];
	size_t count = 1;
	char suffix[5] = "0000";

	bt_id_get(addrs, &count); /* returns void in Zephyr 4.x */
	if (count == 1) {
		snprintk(suffix, sizeof(suffix), "%02X%02X", addrs[0].a.val[1], addrs[0].a.val[0]);
	}
	snprintk(out, cap, "TOMS-RM-%s", suffix);
}

int rm_ble_start(void)
{
	toms_state_table_init(&table);
	toms_pair_window_init(&pair_window);
	toms_late_init(&late);
	toms_wire_reset(&wire);
	toms_config_defaults(&cfg);
	toms_clock_init(&rm_clock);
	rm_ota_init();

	int rc = bt_enable(NULL);
	if (rc != 0) {
		LOG_ERR("bt_enable failed (rc=%d)", rc);
		return rc;
	}

	/* With CONFIG_BT_SETTINGS the identity and bonds live in NVS. Zephyr
	 * requires the "bt/" tree to be loaded AFTER bt_enable (its handler
	 * needs the stack up; loading earlier resets the board at boot - measured
	 * 2026-11-01). This also restores the stored identity, so pairing
	 * survives the OTA reboot. */
	settings_load();

	make_name(adv_name, sizeof(adv_name));
	bt_set_name(adv_name);

	int rc_auth = bt_conn_auth_cb_register(&auth_cb);

	if (rc_auth != 0) {
		LOG_ERR("auth cb register failed (rc=%d)", rc_auth);
	}
	rc_auth = bt_conn_auth_info_cb_register(&auth_info_cb);

	if (rc_auth != 0) {
		LOG_ERR("auth info register failed (rc=%d)", rc_auth);
	}

	rc = start_advertising();
	if (rc == 0) {
		LOG_INF("advertising as %s", adv_name);
	}
	return rc;
}

bool rm_ble_connected(void)
{
	return current_conn != NULL;
}

void rm_ble_set_sim_card_cb(rm_ble_sim_card_cb_t cb)
{
	sim_cb = cb;
}

void rm_ble_get_config(struct toms_config_msg *out)
{
	*out = cfg;
}

uint32_t rm_ble_epoch(void)
{
	return toms_clock_epoch(&rm_clock, k_uptime_get());
}

void rm_ble_get_status(struct rm_ble_status *out)
{
	memset(out, 0, sizeof(*out));
	strncpy(out->name, adv_name[0] != '\0' ? adv_name : "STARTING", sizeof(out->name) - 1);
	out->advertising = advertising;
	out->connected = current_conn != NULL;
	out->card_notify = card_notify;
	out->check_notify = check_notify;
	out->hb_notify = hb_notify;
	out->ack_notify = ack_notify;
	out->time_synced = rm_clock.synced;
	out->mtu = current_conn != NULL ? bt_gatt_get_mtu(current_conn) : 0;
	out->rx_writes = rx_writes;
	out->rx_rejected = rx_rejected;
	out->last_write_char = last_write_char;
	out->state_acked = state_acked;
	out->read_acked = read_acked;
	out->tx_card = tx_card;
	out->tx_heartbeat = tx_heartbeat;
	out->paid_sent = paid_sent;
	out->paid_replied = paid_replied;
	out->paid_timeouts = paid_timeouts;

	k_mutex_lock(&table_lock, K_FOREVER);
	out->state_version = table.version;
	out->state_count = table.count;
	k_mutex_unlock(&table_lock);
}

uint8_t rm_ble_state_lookup(const uint8_t *uid, uint8_t uid_len)
{
	k_mutex_lock(&table_lock, K_FOREVER);
	uint8_t status = toms_state_table_lookup(&table, uid, uid_len);
	k_mutex_unlock(&table_lock);
	return status;
}

int rm_ble_notify_ota(const uint8_t *data, size_t len)
{
	return NOTIFY(0x0C, ota_notify, data, len);
}

int rm_ble_notify_card_read(const uint8_t *data, size_t len)
{
	int rc = notify_signed(0x01, card_notify, data, len);

	if (rc == 0) {
		tx_card++;
	}
	return rc;
}

int rm_ble_notify_heartbeat(const uint8_t *data, size_t len)
{
	int rc = notify_signed(0x05, hb_notify, data, len);

	if (rc == 0) {
		tx_heartbeat++;
	}
	return rc;
}

int rm_ble_paid_check(const uint8_t *uid, uint8_t uid_len, uint32_t timeout_ms,
		      uint8_t *verdict)
{
	uint8_t frame[5 + TOMS_UID_MAX];
	uint32_t seq = (uint32_t)atomic_inc(&check_seq_counter) + 1u;
	int len = toms_codec_encode_paid_check(frame, sizeof(frame), seq, uid, uid_len);

	if (len < 0) {
		return len;
	}
	if (current_conn == NULL || !check_notify) {
		return -ENOTCONN;
	}

	k_sem_reset(&reply_sem);
	k_spinlock_key_t lk = k_spin_lock(&late_lock);

	pending_seq = seq;
	waiting_reply = true;
	k_spin_unlock(&late_lock, lk);

	int rc = NOTIFY(0x03, check_notify, frame, (size_t)len);
	if (rc != 0) {
		lk = k_spin_lock(&late_lock);
		waiting_reply = false;
		k_spin_unlock(&late_lock, lk);
		return rc;
	}
	paid_sent++;

	if (k_sem_take(&reply_sem, K_MSEC(timeout_ms)) != 0) {
		lk = k_spin_lock(&late_lock);
		/* A reply that slipped in between the timeout and this lock still counts as in time. */
		bool got = k_sem_take(&reply_sem, K_NO_WAIT) == 0;

		waiting_reply = false;
		if (!got) {
			toms_late_note_timeout(&late, seq);
		}
		k_spin_unlock(&late_lock, lk);
		if (!got) {
			paid_timeouts++;
			return -ETIMEDOUT;
		}
	} else {
		lk = k_spin_lock(&late_lock);
		waiting_reply = false;
		k_spin_unlock(&late_lock, lk);
	}
	paid_replied++;
	*verdict = reply_verdict;
	return 0;
}

void rm_ble_set_diag_cmd_cb(rm_ble_diag_cmd_cb_t cb)
{
	diag_cb = cb;
}

/* A real round trip to the Bluetooth controller: the host sends HCI Read Local Version and the
 * controller must answer. If the stack or the controller is wedged this blocks or fails, and the
 * caller stops reporting the BLE task alive, so the watchdog is not fed. */
int rm_ble_probe(void)
{
	struct net_buf *rsp = NULL;
	int rc = bt_hci_cmd_send_sync(BT_HCI_OP_READ_LOCAL_VERSION_INFO, NULL, &rsp);

	if (rsp != NULL) {
		net_buf_unref(rsp);
	}
	return rc;
}

uint8_t rm_ble_wire_version(void)
{
	return wire.version;
}

uint16_t rm_ble_late_replies(void)
{
	k_spinlock_key_t key = k_spin_lock(&late_lock);
	uint16_t n = toms_late_count(&late);

	k_spin_unlock(&late_lock, key);
	return n;
}

bool rm_ble_card_subscribed(void)
{
	return current_conn != NULL && card_notify;
}

int rm_ble_notify_diag(const uint8_t *data, size_t len)
{
	return NOTIFY(0x0E, diag_notify, data, len);
}
