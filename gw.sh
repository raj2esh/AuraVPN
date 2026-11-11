#!/bin/bash
# ./gw.sh <android|backend> <gradle args>  -> runs on himtenduh, log in logs/<dir>.log
D=$1; shift
ssh himtenduh "source ~/RJ/AuraVPN/env.sh; mkdir -p ~/RJ/AuraVPN/logs; cd ~/RJ/AuraVPN/$D && gradle --console=plain $* > ~/RJ/AuraVPN/logs/$D.log 2>&1; echo exit=\$?; grep -E '^(e|w): |FAILED|BUILD|tests completed|error:' ~/RJ/AuraVPN/logs/$D.log | grep -v '^w:' | head -50"
