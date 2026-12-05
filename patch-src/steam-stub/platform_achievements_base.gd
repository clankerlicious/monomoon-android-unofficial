




class_name PlatformAchievementsBase
extends RefCounted


signal completed_achievements_fetched()




var completed_achievements: Array[AchievementConfig.AchievementID] = []



func fetch_completed_achievements(_configs: Array[AchievementConfig]) -> void :
	completed_achievements_fetched.emit()

func is_marked_as_completed(id: AchievementConfig.AchievementID) -> bool:
	if id in completed_achievements: return true
	if EngineDebugger.is_active():
		return true
	return false



func unlock(_config: AchievementConfig) -> void :
	pass




func report_progress(_config: AchievementConfig, _current: int) -> void :
	pass
