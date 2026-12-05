




class_name AchievementConfig
extends Resource



enum AchievementID{
	NONE = -1, 
	SEA_DRAGON = 0, 
	EARTH_DRAGON = 1, 
	SKY_DRAGON = 2, 
	SKY_MOON = 3, 
	CROWN_RELIC = 4, 
	AMULET_RELIC = 5, 
	SCALES_RELIC = 6, 
	FRUIT_RELIC = 7, 
	SKULL_RELIC = 8, 
	HOURGLASS_RELIC = 9, 
	WAND_RELIC = 10, 
	MIRROR_RELIC = 11, 
	BOOK = 12, 
	ORBS = 13, 
	MONOMOON = 14, 
}


@export var id: AchievementID = AchievementID.NONE
@export var display_name: StringName = &""
@export var description: StringName = &""
@export var icon: Texture2D = null


@export var parts: int = 0



@export var report_every: int = 1


@export var steam_id: StringName = &""




@export var steam_stat_id: StringName = &""




@export var playstation_id: int = -1




@export var xbox_id: StringName = &""
