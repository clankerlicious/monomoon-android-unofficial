extends Node

## Compile-only stand-in for the game's GUIDE autoload, so steamworks.gd can
## name it. Never injected: the player's pack supplies the real one. Everything
## the port calls on GUIDE (`has_method`, `call`, `get_method_list`) is an Object
## method, so this file needs no members of its own.
