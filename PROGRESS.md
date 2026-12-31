Цель: ETAPE 0 — закрыть хвосты перед Фазой 2 (terrain).
Сделано [x]: WP-1 (4fad686), WP-2 (8da6884), WP-3 USB (4e8c439).
Сделано [x]: WP-4 политика транспортов (TransportPolicy + локи + atomic switch + retry); полный прогон: 736 tests, 1 failed (pre-existing), 1 skipped.
Блокер (pre-existing, воспроизведён на чистом 8da6884): SessionReplayTest singleWriter withinSource failure at line 654 (cluster #0 got 1). Не от WP-3/4.
Следующий шаг: коммит 4 (WP-4), затем WP-5 (park log 31.12 replay), WP-6 финальный гейт.
BACKLOG: switch-jump slew continuity; passive window keep-inside-zone; two-point quick calibration; adaptive sigma_r; expert advice rules; TacticalAdvisor+TTS (3a); SLM paraphraser (3b, optional); terrain NLOS offline validation (Phase 2); ground-truth dataset collection.