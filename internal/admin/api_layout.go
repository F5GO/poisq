package admin

// Данный файл api_layout.go показывает и меняет корень раскладки медиатеки («Настройки → Медиатека»).

import (
	"encoding/json"
	"net/http"

	"github.com/F5GO/poisq/internal/metadata"
)

// SetLibraryLayout подключает раскладку медиатеки по папкам «Исполнитель/Альбом».
func (s *AdminServer) SetLibraryLayout(layout *metadata.LibraryLayoutService) { s.layout = layout }

// handleLayout: GET — корни библиотек; PUT {library, root} — задать корень вручную (пустой root — автоматически).
func (s *AdminServer) handleLayout(w http.ResponseWriter, r *http.Request) {
	if s.layout == nil {
		writeJSONError(w, http.StatusServiceUnavailable, "раскладка медиатеки недоступна")
		return
	}
	switch r.Method {
	case http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]any{"roots": s.layout.Roots(r.Context())})
	case http.MethodPut:
		var req struct {
			Library string `json:"library"`
			Root    string `json:"root"`
		}
		r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Library == "" || len(req.Library) > 4096 || len(req.Root) > 4096 {
			writeJSONError(w, http.StatusBadRequest, "invalid layout request")
			return
		}
		if err := s.layout.SetRootOverride(req.Library, req.Root); err != nil {
			writeJSONError(w, http.StatusUnprocessableEntity, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"roots": s.layout.Roots(r.Context())})
	default:
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}
