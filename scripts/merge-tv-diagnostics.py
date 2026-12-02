#!/usr/bin/env python3
"""Merge the legacy TV model/profile diagnostics into the single dashboard."""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"
screen = root / "app" / "src/main/java/ru/tvapk/installer/TvDiagnosticsScreen.kt"
app_root = upstream / "app/src/main/kotlin/tv/cleanyour/app/AppRoot.kt"
manage = upstream / "feature/manage/src/main/kotlin/tv/cleanyour/feature/manage/ManageScreens.kt"

def replace_once(path: Path, old: str, new: str) -> None:
    data = path.read_text(encoding="utf-8")
    if new and new in data:
        return
    count = data.count(old)
    if count != 1:
        raise SystemExit(f"Expected one merge anchor in {path}, found {count}: {old[:120]!r}")
    path.write_text(data.replace(old, new), encoding="utf-8")


def remove_between(path: Path, start: str, end: str) -> None:
    data = path.read_text(encoding="utf-8")
    if start not in data:
        return
    if data.count(start) != 1 or data.count(end) != 1:
        raise SystemExit(f"Expected unique diagnostics section boundaries in {path}")
    a = data.index(start)
    b = data.index(end, a)
    if b <= a:
        raise SystemExit(f"Invalid diagnostics section boundaries in {path}")
    path.write_text(data[:a] + data[b:], encoding="utf-8")

# Reuse the former screen's live metrics, attractive radial charts, model/profile
# scan, and package safety report as content inside the unified dashboard.
replace_once(screen,
    "fun TvDiagnosticsScreen(onBack: () -> Unit) {",
    "fun TvDiagnosticsContent() {")
replace_once(screen,
    """    val d = diagnostic
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Диагностика ТВ", fontWeight = FontWeight.SemiBold) },
            navigationIcon = { TextButton(onClick = onBack) { Text("← Назад") } },
            actions = { TextButton(onClick = { refresh() }, enabled = !busy) { Text("Обновить") } }
        )
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.background)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),""",
    """    val d = diagnostic
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 16.dp, vertical = 12.dp),""")
replace_once(screen,
    """            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun DiagnosticRadialMetric""",
    """            Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun DiagnosticRadialMetric""")

# Remove the lower duplicate entry from the TV management home.
replace_once(manage,
    """            ListRow("Диагностика ТВ", subtitle = "Оперативная память, процессор, температура и хранилище", onClick = onTvDiagnostics)
""",
    "")
# Remove the now-unused callback from ManageScreen (other callbacks remain).
replace_once(manage, ", onTvDiagnostics: () -> Unit = {}", "")
# Remove the duplicate route and import; the existing Diagnostics route is the only one.
replace_once(app_root,
    "import ru.tvapk.installer.TvDiagnosticsScreen",
    "import ru.tvapk.installer.TvDiagnosticsContent")
replace_once(app_root, "    @Serializable data object TvDiagnostics : Dest\n", "")
replace_once(app_root, '        "tvdiagnostics" -> Dest.TvDiagnostics\n', "")
replace_once(app_root,
    """                entry<Dest.TvDiagnostics> {
                    TvDiagnosticsScreen(onBack = { go("back") })
                }
""",
    "")
replace_once(app_root, ', onTvDiagnostics = { go("tvdiagnostics") }', "")

# The one Diagnostics button opens a single page. Put the legacy charts and
# temperature at the top, then keep the newer network/startup/HOME/app checks below.
# Remove the duplicated health summary (RAM/storage/CPU rows and rings); those
# resource readings already live in the legacy chart panel.
replace_once(manage,
    "fun DiagnosticsScreen(state: ManageState, onIntent: (ManageIntent) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {",
    "fun DiagnosticsScreen(state: ManageState, onIntent: (ManageIntent) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier, extraContent: @Composable () -> Unit = {}) {")
remove_between(manage,
    '        SectionLabel("Состояние и производительность")',
    '        SectionLabel("Сеть и подключение")')
# The app inventory belongs exclusively to the dedicated TV Apps section.
# Remove its filter state, description and entire rendered package list.
replace_once(manage,
    '    var packageFilter by rememberSaveable(tv?.id?.value) { mutableStateOf("") }\n',
    '')
replace_once(manage,
    '        Body("Единый отчёт: модель и сведения об устройстве, память, сеть, автозапуск, домашний экран и установленные приложения. Проверки только читают данные — настройки и приложения не меняются.", Modifier.padding(top = 8.dp))',
    '        Body("Проверка состояния телевизора: ресурсы, температура, сеть, автозапуск и домашний экран. Все проверки только читают данные — настройки и приложения не меняются.", Modifier.padding(top = 8.dp))')
remove_between(manage,
    '        SectionLabel("Установленные приложения и пакеты")',
    '\\n    }\\n}\\n\\n// Dedicated ADB terminal')
replace_once(manage,
    '        ScreenTitle("Диагностика", titleTop)\n',
    '        ScreenTitle("Диагностика", titleTop)\n        extraContent()\n')
replace_once(manage,
    """            if (filteredApps.isEmpty()) Body("По этому запросу приложения не найдены.", Modifier.padding(top = 8.dp))
        }
        extraContent()
    }
}""",
    """            if (filteredApps.isEmpty()) Body("По этому запросу приложения не найдены.", Modifier.padding(top = 8.dp))
        }
    }
}""")
replace_once(app_root,
    'DiagnosticsScreen(state, m::dispatch, onBack = { go("back") })',
    'DiagnosticsScreen(state, m::dispatch, onBack = { go("back") }, extraContent = { TvDiagnosticsContent() })')

print("Unified diagnostics assembled: legacy resource charts and temperature first; duplicate health panel removed; network/startup/HOME/apps follow; ADB terminal remains separate.")
