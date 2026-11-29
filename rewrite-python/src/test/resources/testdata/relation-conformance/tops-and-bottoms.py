# cells: Top type
# cells: Bottom type
# cells: Gradual typing escape
# cells: Unchecked and raw conversion
from typing import Any, Never

anything: Any = 1
an_object: object = 1
nothing: Never = None  # type: ignore[assignment]
a_str: str = ""
an_int: int = 1
