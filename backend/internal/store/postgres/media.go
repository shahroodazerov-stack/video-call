package postgres

import (
	"bytes"
	"context"
	"time"

	"github.com/jackc/pgx/v5"

	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/ulid"
)

var _ store.MediaStore = (*Store)(nil)

func (s *Store) CreateMedia(ctx context.Context, m store.MediaObject) error {
	_, err := s.pool.Exec(ctx, `INSERT INTO media_objects (id, owner_id, total_size, chunk_size, chunk_count, created_at, expires_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7)`, m.ID[:], m.OwnerID[:], m.TotalSize, m.ChunkSize, m.ChunkCount, m.CreatedAt, m.ExpiresAt)
	return mapErr(err)
}

const mediaColumns = `id, owner_id, total_size, chunk_size, chunk_count, received, completed_at, created_at, expires_at`

func scanMedia(row pgx.Row) (store.MediaObject, error) {
	var m store.MediaObject
	var id, owner []byte
	var completed *time.Time
	if err := row.Scan(&id, &owner, &m.TotalSize, &m.ChunkSize, &m.ChunkCount, &m.Received, &completed, &m.CreatedAt, &m.ExpiresAt); err != nil {
		return m, mapErr(err)
	}
	m.ID, m.OwnerID = idOf(id), idOf(owner)
	if completed != nil {
		m.CompletedAt = *completed
	}
	return m, nil
}

func (s *Store) GetMedia(ctx context.Context, id ulid.ID) (store.MediaObject, error) {
	return scanMedia(s.pool.QueryRow(ctx, `SELECT `+mediaColumns+` FROM media_objects WHERE id = $1`, id[:]))
}

func (s *Store) PutChunk(ctx context.Context, c store.MediaChunk, now time.Time) (store.MediaObject, error) {
	var out store.MediaObject
	err := pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		// The row lock serialises concurrent chunk writes for one object.
		m, err := scanMedia(tx.QueryRow(ctx, `SELECT `+mediaColumns+` FROM media_objects WHERE id = $1 FOR UPDATE`, c.MediaID[:]))
		if err != nil {
			return err
		}
		if c.Index < 0 || c.Index >= m.ChunkCount {
			return store.ErrInvalidInput
		}
		tag, err := tx.Exec(ctx, `INSERT INTO media_chunks (media_id, chunk_index, size, sha256, object_key)
			VALUES ($1, $2, $3, $4, $5) ON CONFLICT (media_id, chunk_index) DO NOTHING`,
			c.MediaID[:], c.Index, c.Size, c.SHA256, c.ObjectKey)
		if err != nil {
			return mapErr(err)
		}
		if tag.RowsAffected() == 0 {
			var prev []byte
			if err := tx.QueryRow(ctx, `SELECT sha256 FROM media_chunks WHERE media_id = $1 AND chunk_index = $2`,
				c.MediaID[:], c.Index).Scan(&prev); err != nil {
				return mapErr(err)
			}
			if !bytes.Equal(prev, c.SHA256) {
				return store.ErrConflict
			}
			out = m
			return nil
		}
		out, err = scanMedia(tx.QueryRow(ctx, `UPDATE media_objects SET received = received + $2,
			completed_at = CASE WHEN completed_at IS NULL AND
				(SELECT count(*) FROM media_chunks WHERE media_id = $1) = chunk_count THEN $3 ELSE completed_at END
			WHERE id = $1 RETURNING `+mediaColumns, c.MediaID[:], c.Size, now))
		return err
	})
	return out, err
}

func (s *Store) Chunks(ctx context.Context, id ulid.ID) ([]store.MediaChunk, error) {
	var exists bool
	if err := s.pool.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM media_objects WHERE id = $1)`, id[:]).Scan(&exists); err != nil {
		return nil, err
	}
	if !exists {
		return nil, store.ErrNotFound
	}
	rows, err := s.pool.Query(ctx, `SELECT chunk_index, size, sha256, object_key FROM media_chunks
		WHERE media_id = $1 ORDER BY chunk_index`, id[:])
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []store.MediaChunk{}
	for rows.Next() {
		c := store.MediaChunk{MediaID: id}
		if err := rows.Scan(&c.Index, &c.Size, &c.SHA256, &c.ObjectKey); err != nil {
			return nil, err
		}
		out = append(out, c)
	}
	return out, rows.Err()
}

func (s *Store) DeleteMedia(ctx context.Context, id ulid.ID) error {
	tag, err := s.pool.Exec(ctx, `DELETE FROM media_objects WHERE id = $1`, id[:])
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return store.ErrNotFound
	}
	return nil
}

func (s *Store) ExpiredMedia(ctx context.Context, now, createdBefore time.Time, limit int) ([]ulid.ID, error) {
	rows, err := s.pool.Query(ctx,
		`SELECT id FROM media_objects WHERE id < $1 AND expires_at < $2 ORDER BY id LIMIT $3`,
		ulidTimePrefix(createdBefore), now, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []ulid.ID
	for rows.Next() {
		var id []byte
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		out = append(out, idOf(id))
	}
	return out, rows.Err()
}

// ulidTimePrefix is the 48-bit big-endian millisecond prefix of ULIDs minted at t: every id created earlier sorts
// below it.
func ulidTimePrefix(t time.Time) []byte {
	ms := uint64(max(t.UnixMilli(), 0))
	return []byte{byte(ms >> 40), byte(ms >> 32), byte(ms >> 24), byte(ms >> 16), byte(ms >> 8), byte(ms)}
}

func (s *Store) MediaOwnedBy(ctx context.Context, owner ulid.ID) ([]ulid.ID, error) {
	rows, err := s.pool.Query(ctx, `SELECT id FROM media_objects WHERE owner_id = $1 ORDER BY id`, owner[:])
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []ulid.ID
	for rows.Next() {
		var id []byte
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		out = append(out, idOf(id))
	}
	return out, rows.Err()
}
