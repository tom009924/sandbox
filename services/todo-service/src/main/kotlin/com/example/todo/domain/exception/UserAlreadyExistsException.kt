package com.example.todo.domain.exception

class UserAlreadyExistsException(username: String) :
    RuntimeException("User with username '$username' already exists")
