# cells: Literal and singleton types
# cells: Enum semantics
# cells: Sealed hierarchies and exhaustiveness
from enum import Enum
from typing import Literal

class Direction(Enum):
    NORTH = 1
    SOUTH = 2

literal_a: Literal["a"] = "a"
widened: str = "a"
literal_one: Literal[1] = 1
an_int: int = 1
direction: Direction = Direction.NORTH
a_str: str = ""
an_int: int = 1
