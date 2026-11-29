# cells: Flow-sensitive typing
from typing import Any, cast

anything: Any = ""

# Inferred where the checker allows it: an annotation would fix the type and the narrowing would
# contribute nothing. ty narrows `anything` inside the isinstance guard.
by_cast = cast(str, anything)
by_isinstance = anything if isinstance(anything, str) else ""
by_int_guard = anything if isinstance(anything, int) else 0

a_str: str = ""
an_int: int = 1
an_object: object = 1
