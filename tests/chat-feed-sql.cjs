'use strict';
// Лента чатов (0.10.22): запрос Store.chatFeed на настоящей SQLite — последнее сообщение,
// время последней активности, число ответов пользователя и порядок «свежие сверху».
const fs = require('node:fs');
const { DatabaseSync } = require('node:sqlite');
const assert = require('node:assert/strict');

const source = fs.readFileSync(__dirname + '/../app/src/main/java/app/fastnotes/Store.java', 'utf8');
const method = source.slice(source.indexOf('public List<ChatFeed.Row> chatFeed()'));
const last = /String last = "([^"]+)";/.exec(method)[1];
const raw = /rawQuery\(\s*([\s\S]*?),\s*null\)\)/.exec(method)[1];
const sql = raw
  .split('+')
  .map((part) => part.trim())
  .map((part) => (part === 'last' ? last : JSON.parse(part)))
  .join('');

const db = new DatabaseSync(':memory:');
db.exec(`CREATE TABLE chats(id INTEGER PRIMARY KEY, title TEXT, created INTEGER, note INTEGER DEFAULT 0, origin TEXT DEFAULT 'user');
CREATE TABLE messages(id INTEGER PRIMARY KEY, chat INTEGER REFERENCES chats(id) ON DELETE CASCADE,
 role TEXT, body TEXT, sources TEXT, created INTEGER, draft TEXT DEFAULT '');`);
db.exec(`INSERT INTO chats VALUES(1,'Старый',100,0,'user'),(2,'Новый без ответа',500,0,'user'),(3,'Помощник',200,7,'agent');
INSERT INTO messages(chat,role,body,sources,created,draft) VALUES
 (1,'user','вопрос','[]',110,''),(1,'assistant','ответ','[]',900,''),
 (3,'assistant','Как продвигается?','[]',300,'{"kind":"progress","note":7}');`);
const rows = db.prepare(sql).all().map((r) => Object.values(r));
assert.deepEqual(rows.map((r) => r[0]), [1, 2, 3], 'order by last activity');
assert.equal(rows[0][5], 'ответ', 'last message body');
assert.equal(rows[0][6], 'assistant', 'last message role');
assert.equal(rows[0][8], 900, 'time of last message');
assert.equal(rows[0][9], 1, 'user messages');
assert.equal(rows[1][5], null, 'chat without messages');
assert.equal(rows[1][8], 500, 'falls back to chat creation');
assert.equal(rows[2][7], '{"kind":"progress","note":7}', 'draft of last message');
assert.equal(rows[2][9], 0, 'no user answers');

// Run the actual sidecar DDL and message reader against a pre-existing SQLite chat.
assert.match(source, /super\(context, name, null, 27\)/, 'sidecar bumps SQLite schema from 26 to 27');
const onCreate = source.slice(source.indexOf('public void onCreate('), source.indexOf('public void onUpgrade('));
assert.match(onCreate, /createMessagePresentation\(db\);/, 'fresh databases create the sidecar');
assert.match(source, /if \(oldV < 27\) createMessagePresentation\(db\);/, 'v26 databases migrate the sidecar');
const createSidecar = /void createMessagePresentation\([^)]*\)\s*\{\s*db\.execSQL\(([\s\S]*?)\);/.exec(source)[1];
const readMessages = /public JSONArray messages\([^)]*\)[\s\S]*?\.rawQuery\(\s*([\s\S]*?),\s*new String\[\]/.exec(source)[1];
const strings = (expression) => expression.match(/"(?:[^"\\]|\\.)*"/g).map(JSON.parse).join('');
db.exec(strings(createSidecar));
const read = db.prepare(strings(readMessages));
read.setReturnArrays(true);
assert.deepEqual(read.all(1), [
  ['user', 'вопрос', '[]', 1, '', '', ''],
  ['assistant', 'ответ', '[]', 2, '', '', ''],
], 'v26 messages preserve text/order and have empty local metadata');
db.prepare('INSERT INTO message_presentation(message,layout,request_details) VALUES(?,?,?)').run(2, 'layout', 'usage');
assert.deepEqual(read.all(1)[1], ['assistant', 'ответ', '[]', 2, '', 'layout', 'usage']);
db.exec('DELETE FROM chats WHERE id=1');
assert.equal(db.prepare('SELECT COUNT(*) AS count FROM message_presentation').get().count, 0, 'deletion cascades');
console.log('chat feed SQL ok');
