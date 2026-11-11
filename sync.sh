#!/bin/bash
# Mirror local sources to himtenduh (builds happen there).
rsync -a --delete --exclude build --exclude .gradle --exclude .gradle-home --exclude .android-user-home --exclude .tools --exclude local.properties --exclude logs --exclude build-output \
  /home/raj/AuraVPN/ himtenduh:RJ/AuraVPN/
