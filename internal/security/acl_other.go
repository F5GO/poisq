//go:build !linux

package security

// ManagedByACL: вне Linux медиатека в контейнере не обслуживается, ACL не учитываются.
func ManagedByACL(string) bool { return false }
