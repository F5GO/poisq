package db

// Данный файл repo_tracks_rekey.go переносит данные Studio на новый ID трека. Navidrome может выдать файлу новый
// ID — после переноса в другую папку или правки тегов. Раньше старая запись удалялась, и каскадом пропадали
// правки, история, тексты и отпечатки. Теперь все ссылки переписываются на новый ID одной транзакцией.

import (
	"database/sql"
	"fmt"
	"strings"
)

// adoptTrackPath отдаёт новому ID данные записи, которая занимала тот же путь.
func (r *TrackRepository) adoptTrackPath(path, newID string) error {
	tx, err := r.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := tx.Exec(`PRAGMA defer_foreign_keys = ON`); err != nil {
		return err
	}
	if err := adoptTrackPathTx(tx, path, newID); err != nil {
		return err
	}
	return tx.Commit()
}

func adoptTrackPathTx(tx *sql.Tx, path, newID string) error {
	var oldID string
	err := tx.QueryRow(`SELECT id FROM tracks WHERE file_path = ? AND id != ? LIMIT 1`, path, newID).Scan(&oldID)
	if err == sql.ErrNoRows {
		return nil
	}
	if err != nil {
		return err
	}
	var exists int
	switch err := tx.QueryRow(`SELECT 1 FROM tracks WHERE id = ?`, newID).Scan(&exists); {
	case err == nil:
		// Обе записи уже есть: прежнее поведение, повтор убирается.
		_, err = tx.Exec(`DELETE FROM tracks WHERE file_path = ? AND id != ?`, path, newID)
		return err
	case err != sql.ErrNoRows:
		return err
	}
	return rekeyTrackTx(tx, oldID, newID)
}

// rekeyTrackTx переписывает ID трека во всех таблицах. Внешние ключи транзакции должны быть отложены.
func rekeyTrackTx(tx *sql.Tx, oldID, newID string) error {
	if oldID == "" || newID == "" || oldID == newID {
		return fmt.Errorf("invalid track rekey")
	}
	if _, err := tx.Exec(`UPDATE tracks SET id = ? WHERE id = ?`, newID, oldID); err != nil {
		return err
	}
	byTrackID, err := tablesWithColumn(tx, "track_id")
	if err != nil {
		return err
	}
	for _, table := range byTrackID {
		quoted := quoteIdent(table)
		if _, err := tx.Exec(`UPDATE OR IGNORE `+quoted+` SET track_id = ? WHERE track_id = ?`, newID, oldID); err != nil {
			return err
		}
		if _, err := tx.Exec(`DELETE FROM `+quoted+` WHERE track_id = ?`, oldID); err != nil {
			return err
		}
	}
	byScope, err := tablesWithColumn(tx, "scope_id")
	if err != nil {
		return err
	}
	for _, table := range byScope {
		quoted := quoteIdent(table)
		if _, err := tx.Exec(`UPDATE OR IGNORE `+quoted+` SET scope_id = ? WHERE scope = 'track' AND scope_id = ?`, newID, oldID); err != nil {
			return err
		}
		if _, err := tx.Exec(`DELETE FROM `+quoted+` WHERE scope = 'track' AND scope_id = ?`, oldID); err != nil {
			return err
		}
	}
	_, err = tx.Exec(`UPDATE staging_changes SET target_id = ? WHERE scope = 'track' AND target_id = ?`, newID, oldID)
	return err
}

// tablesWithColumn перечисляет таблицы схемы с указанной колонкой; имена берутся из самой схемы, не из ввода.
func tablesWithColumn(tx *sql.Tx, column string) ([]string, error) {
	rows, err := tx.Query(`SELECT m.name FROM sqlite_master m, pragma_table_info(m.name) p
		WHERE m.type = 'table' AND m.name != 'tracks' AND m.name NOT LIKE 'sqlite_%' AND p.name = ? ORDER BY m.name`, column)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return nil, err
		}
		out = append(out, name)
	}
	return out, rows.Err()
}

func quoteIdent(name string) string { return `"` + strings.ReplaceAll(name, `"`, `""`) + `"` }
