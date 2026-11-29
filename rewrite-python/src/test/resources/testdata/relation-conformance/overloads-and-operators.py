# cells: Overload resolution and specificity
# cells: Operators resolved as methods
# cells: User-defined conversions
from typing import overload

class Celsius:
    def __add__(self, other: "Celsius") -> "Celsius": return self
    def __float__(self) -> float: return 0.0
    def __getitem__(self, index: int) -> str: return ""

@overload
def pick(value: str) -> str: ...
@overload
def pick(value: int) -> int: ...
def pick(value): return value

celsius: Celsius = Celsius()
by_str: str = pick("")
by_int: int = pick(1)
a_float: float = 1.0
