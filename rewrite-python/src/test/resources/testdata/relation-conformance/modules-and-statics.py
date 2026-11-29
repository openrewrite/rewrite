# cells: Module or assembly qualification
# cells: Out-of-module depth
# cells: Static-only types
# cells: One type from many declarations
# cells: Configuration-dependent attribution
import datetime
from collections import OrderedDict

a_date: datetime.date = datetime.date(2026, 1, 1)
a_datetime: datetime.datetime = datetime.datetime(2026, 1, 1)
ordered: OrderedDict[str, int] = OrderedDict()
a_dict: dict[str, int] = {}
a_str: str = ""
