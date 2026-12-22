import { DurableObject } from 'cloudflare:workers';
export { default } from './index.mjs';

// Each tab has its own ordered list and unique X post IDs.
export class CommunityBoard extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec(`CREATE TABLE IF NOT EXISTS posts (
      id TEXT PRIMARY KEY, author TEXT NOT NULL, userId TEXT NOT NULL,
      postedBy TEXT NOT NULL, comment TEXT NOT NULL
    )`);
  }

  list() {
    return this.sql.exec('SELECT * FROM posts ORDER BY rowid DESC').toArray();
  }

  add({ id, author, userId, postedBy, comment }) {
    return this.sql.exec(
      'INSERT INTO posts VALUES (?, ?, ?, ?, ?) ON CONFLICT(id) DO NOTHING RETURNING id',
      id, author, userId, postedBy, comment,
    ).toArray().length > 0;
  }

  remove(id, userId, isAdmin) {
    return this.sql.exec(
      'DELETE FROM posts WHERE id = ? AND (userId = ? OR ? = 1) RETURNING id',
      id, userId, Number(isAdmin),
    ).toArray().length > 0;
  }
}
