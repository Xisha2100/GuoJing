"""Load the restricted server environment without evaluating it as shell code."""

import os
import sys

from dotenv import load_dotenv

# The migration and CLI processes create the initial database and journal, too.
os.umask(0o077)
load_dotenv("/etc/guojing/production.env", override=True, interpolate=False)
os.execv(sys.argv[1], sys.argv[1:])
