Цель: v5.7 честная STALE_FIX причина и GPS watchdog переподписка.
Сделано [x]: SpatialLocator.kt — чистые staleFixSuffix и shouldReregisterGps добавлены.
Сделано [x]: SpatialLocatorTest.kt — пять JVM-к casov добавлено.
Сделано [x]: NavigatorService.kt — suffix в gpsDiagnosticText; watchdog в 1 Hz ticker, независимно от выбраного маяк.
Блокер: гейт по SpatialLocatorTest.xml невозможно проверить — app/build/test-results/testDebugUnitTest excluded by AI policy.
Следующий шаг: разрешить/read-only access to SpatialLocatorTest.xml, затем commit отдельной командой.
Commit не создан: fix(v5.7): honest stale-fix reason + gps re-register watchdog.
