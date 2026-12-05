class_name SteamAchievementsController
extends PlatformAchievementsBase

## Android port replacement for
## res://gg/scripts/game/achievements/steam_achievements_controller.gd.
## Keeps the global class resolvable (AchievementsManager references it at
## compile time) but carries no godotsteam dependency. It is never
## instantiated: AchievementsManager._create_platform_controller() only
## picks it while Steamworks.steam_enabled is true, which it never is on
## this platform -- the base (in-game only) controller is used instead.

func fetch_completed_achievements(_configs: Array[AchievementConfig]) -> void:
	completed_achievements_fetched.emit()


func unlock(_config: AchievementConfig) -> void:
	pass


func report_progress(_config: AchievementConfig, _current: int) -> void:
	pass
